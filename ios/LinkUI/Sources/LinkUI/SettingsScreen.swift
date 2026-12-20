import LinkKit
import SwiftUI

/// Settings › Pixel battery: Link's battery care, with a change on its way made on it.
public struct BatteryCareUiState: Sendable, Equatable {
    public var care: BatteryCare
    /// A change is on its way: the controls are off.
    public var saving: Bool
    public var error: String?

    public init(care: BatteryCare, saving: Bool = false, error: String? = nil) {
        self.care = care
        self.saving = saving
        self.error = error
    }
}

/// Settings › Gateway › This Pixel: the row's line, and whether something there needs a look.
public struct PixelRowState: Sendable, Equatable {
    /// "Silenced · Fewer screen wakes", "Off · the Pixel's own settings".
    public var summary: String
    /// A choice was changed on the Pixel, can't be applied there, or waits for the owner's OK.
    public var attention: Bool

    public init(summary: String, attention: Bool = false) {
        self.summary = summary
        self.attention = attention
    }
}

/// Settings › Phones: the row that opens Phones after the phone's own check.
public struct PhonesRowState: Sendable, Equatable {
    /// The check is on screen.
    public var checking: Bool
    /// Why Phones didn't open ("Set a screen lock to manage phones").
    public var message: String?

    public init(checking: Bool = false, message: String? = nil) {
        self.checking = checking
        self.message = message
    }
}

/// Settings › WhatsApp: Link's linked device, shown once the server said it has WhatsApp.
public struct WhatsAppRowState: Sendable, Equatable {
    /// "Linked to your primary phone", "Paused on Link", "Not linked".
    public var summary: String
    public var attention: Bool

    public init(summary: String, attention: Bool = false) {
        self.summary = summary
        self.attention = attention
    }

    public init(_ connection: WhatsAppConnection) {
        switch connection {
        case .connected: self.init(summary: "Linked to your primary phone")
        case .connecting: self.init(summary: "Linked · connecting")
        case .offline: self.init(summary: "Linked · offline on Link", attention: true)
        case .paused: self.init(summary: "Paused on Link", attention: true)
        case .notLinked, .absent: self.init(summary: "Not linked")
        case .unavailable: self.init(summary: "Not available on Link", attention: true)
        case .unreachable: self.init(summary: "Link not reachable")
        }
    }
}

public struct SettingsUiState: Sendable, Equatable {
    public var deviceName: String
    public var deviceId: String
    /// "10 Dec 2026".
    public var enrolledOn: String
    public var serverHost: String
    /// "Home network" or "Tailscale": the kind of address the server is used at
    /// (`ServerAddress.Kind.label`).
    public var serverKind: String
    /// Result of the app's last API request; nil while unknown.
    public var reachable: Bool?
    /// `push.registered`; nil while unknown.
    public var pushRegistered: Bool?
    /// `push.alert_registered` (texts and line alerts); nil while unknown.
    public var alertsRegistered: Bool?
    /// Contacts access (optional).
    public var contacts: PermissionState
    /// "SIP account checked at 21:02", see `SettingsText.sipLine`.
    public var sipLine: String
    public var sipOk: Bool?
    public var checking: Bool
    public var paused: Bool
    public var pinMismatch: Bool
    /// The Quiet hours row's value: "Off", "On" or "22:30–07:00"; nil hides the Ringing section
    /// (before Link has answered, and on an older Link).
    public var quietHours: String?
    /// The Pixel battery section; nil hides it (before Link has answered, and on a Link
    /// without battery care).
    public var batteryCare: BatteryCareUiState?
    /// The Calls › Transcripts switch; nil hides it (before Link has answered, and on a Link
    /// without transcripts).
    public var transcripts: TranscriptsUiState?
    /// The Assistant section; nil hides it (before Link has answered, and on a Link without
    /// the receptionist).
    public var receptionist: ReceptionistUiState?
    /// The Phones row; nil hides it (an older Link).
    public var phones: PhonesRowState?
    /// The Gateway section's This Pixel row; nil hides it (no paired Pixel, a Link without
    /// its management, or an older Link).
    public var pixel: PixelRowState?
    /// The Link AI row; nil hides it (a Link without Link AI's settings or status).
    public var linkAI: LinkAIRowState?
    public var whatsapp: WhatsAppRowState?
    /// App preferences › WhatsApp reply suggestions on this iPhone; nil hides them (no WhatsApp
    /// on Link).
    public var whatsappReplies: Bool?
    /// They were on while they went to Google Gemini: the footer says to turn them on again.
    public var whatsappRepliesAskAgain = false
    /// "0.1.0 (1)".
    public var version: String

    public init(
        deviceName: String, deviceId: String, enrolledOn: String, serverHost: String,
        serverKind: String = ServerAddress.Kind.home.label, reachable: Bool?,
        pushRegistered: Bool?, alertsRegistered: Bool? = nil, contacts: PermissionState = .undetermined,
        sipLine: String, sipOk: Bool?, checking: Bool = false, paused: Bool = false, pinMismatch: Bool = false,
        quietHours: String? = nil, batteryCare: BatteryCareUiState? = nil, transcripts: TranscriptsUiState? = nil, receptionist: ReceptionistUiState? = nil,
        phones: PhonesRowState? = nil, pixel: PixelRowState? = nil, linkAI: LinkAIRowState? = nil, whatsapp: WhatsAppRowState? = nil,
        whatsappReplies: Bool? = nil, version: String
    ) {
        self.whatsapp = whatsapp
        self.whatsappReplies = whatsappReplies
        self.deviceName = deviceName
        self.deviceId = deviceId
        self.enrolledOn = enrolledOn
        self.serverHost = serverHost
        self.serverKind = serverKind
        self.reachable = reachable
        self.pushRegistered = pushRegistered
        self.alertsRegistered = alertsRegistered
        self.contacts = contacts
        self.sipLine = sipLine
        self.sipOk = sipOk
        self.checking = checking
        self.paused = paused
        self.pinMismatch = pinMismatch
        self.quietHours = quietHours
        self.batteryCare = batteryCare
        self.transcripts = transcripts
        self.receptionist = receptionist
        self.phones = phones
        self.pixel = pixel
        self.linkAI = linkAI
        self.version = version
    }
}

private final class SettingsDateFormatterCache: @unchecked Sendable {
    static let shared = SettingsDateFormatterCache()
    private let lock = NSLock()
    private var cache: [String: DateFormatter] = [:]

    func format(_ date: Date, pattern: String, timeZone: TimeZone) -> String {
        let key = "\(pattern)|\(timeZone.identifier)|\(timeZone.secondsFromGMT(for: Date(timeIntervalSince1970: 0)))"
        lock.lock()
        defer { lock.unlock() }
        let f: DateFormatter
        if let existing = cache[key] {
            f = existing
        } else {
            f = DateFormatter()
            f.locale = Locale(identifier: "en_GB")
            f.timeZone = timeZone
            f.dateFormat = pattern
            cache[key] = f
        }
        return f.string(from: date)
    }
}

/// The Settings texts, worked out from the model's dates in the phone's time zone.
public enum SettingsText {
    static func format(_ date: Date, _ pattern: String, _ zone: TimeZone) -> String {
        SettingsDateFormatterCache.shared.format(date, pattern: pattern, timeZone: zone)
    }

    /// "10 Dec 2026" from an RFC 3339 time.
    public static func enrolledOn(_ iso: String?, timeZone: TimeZone = .current) -> String {
        guard let date = Timestamp.parse(iso) else { return "" }
        return format(date, "d MMM yyyy", timeZone)
    }

    /// The Calling row: when the last one-off REGISTER succeeded.
    public static func sipLine(checkedAt: Date?, ok: Bool?, now: Date = Date(), timeZone: TimeZone = .current) -> String {
        if ok == false { return "SIP account check failed" }
        guard let checkedAt else { return "SIP account not checked yet" }
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = timeZone
        let time = format(checkedAt, "HH:mm", timeZone)
        if calendar.isDate(checkedAt, inSameDayAs: now) { return "SIP account checked at \(time)" }
        return "SIP account checked on \(format(checkedAt, "d MMM", timeZone)) at \(time)"
    }

    public static func serverLine(host: String, reachable: Bool?, pinMismatch: Bool = false) -> String {
        if pinMismatch { return "\(host) · key changed" }
        return switch reachable {
        case true?: "\(host) · reachable"
        case false?: "Can't reach \(host)"
        case nil: "\(host) · checking…"
        }
    }

    public static func pushLine(_ registered: Bool?) -> String {
        switch registered {
        case true?: "Push ready"
        case false?: "Push not set up"
        case nil: "Checking…"
        }
    }

    /// The Texts and line alerts row (APNs alert pushes).
    public static func alertsLine(_ registered: Bool?) -> String {
        switch registered {
        case true?: "Notifications ready"
        case false?: "Off: allow notifications for Link"
        case nil: "Checking…"
        }
    }

    /// The Contacts row.
    public static func contactsLine(_ state: PermissionState) -> String {
        switch state {
        case .granted: "Names from your contacts"
        case .limited: "Names from the contacts you picked"
        case .denied: "Off: Link shows numbers"
        case .undetermined: "Show names instead of numbers"
        }
    }
}

/// Everything Settings' directory and pages can do, given by the root.
public struct SettingsActions {
    public var onCheckConnection: () -> Void = {}
    public var onLicences: () -> Void = {}
    public var onSignOut: () -> Void = {}
    /// Allow, change the selection (limited access) or open iOS Settings.
    public var onContacts: () -> Void = {}
    /// Server address: switch to another address of the same server.
    public var onChangeAddress: () -> Void = {}
    /// Status, the Link server's page; nil hides it (an older Link without `GET /v1/status`).
    public var onStatus: (() -> Void)?
    /// Quiet hours.
    public var onQuietHours: () -> Void = {}
    /// Pixel battery: the switch or the level changed.
    public var onBatteryCare: (BatteryCareChange) -> Void = { _ in }
    /// Transcripts: the switch turned on or off.
    public var onTranscripts: (Bool) -> Void = { _ in }
    /// Assistant: the switch, the delay or the quiet-hours choice changed.
    public var onReceptionist: (ReceptionistChange) -> Void = { _ in }
    /// Ringing › Decline sends to the assistant (this iPhone only).
    public var onDeclineToAssistant: (Bool) -> Void = { _ in }
    /// Phones: the check, then the screen.
    public var onPhones: () -> Void = {}
    /// Transcripts › Vocabulary.
    public var onVocabulary: () -> Void = {}
    /// Pixel Gateway › This Pixel.
    public var onThisPixel: () -> Void = {}
    /// Link AI.
    public var onLinkAI: () -> Void = {}
    /// WhatsApp account (its own check is on its screen).
    public var onWhatsApp: () -> Void = {}
    /// App preferences › WhatsApp reply suggestions on this iPhone.
    public var onWhatsAppReplies: (Bool) -> Void = { _ in }
    /// One of Settings' own pages (Connection, Ringing & alerts, …).
    public var onPage: (SettingsPage) -> Void = { _ in }

    public init() {}

    /// The directory's link: Settings' own pages open through `onPage`, the others their
    /// screens (Phones after the phone's own check).
    func open(_ page: SettingsPage) {
        switch page {
        case .connection, .ringing, .app, .assistant, .transcripts, .pixel: onPage(page)
        case .quietHours: onQuietHours()
        case .linkAI: onLinkAI()
        case .whatsapp: onWhatsApp()
        case .phones: onPhones()
        case .server: onStatus?()
        }
    }
}

extension SettingsUiState {
    /// The directory's links Link has: the pages of an older Link, or without a Pixel, go.
    public func pages(status: Bool) -> Set<SettingsPage> {
        var pages: Set<SettingsPage> = [.connection, .ringing, .app]
        if quietHours != nil { pages.insert(.quietHours) }
        if receptionist != nil { pages.insert(.assistant) }
        if transcripts != nil { pages.insert(.transcripts) }
        if linkAI != nil { pages.insert(.linkAI) }
        if whatsapp != nil { pages.insert(.whatsapp) }
        if phones != nil { pages.insert(.phones) }
        if pixel != nil || batteryCare != nil { pages.insert(.pixel) }
        if status { pages.insert(.server) }
        return pages
    }

    /// A link's current value in the directory ("Home network", "22:30–07:00", "After 15 s");
    /// empty for none. `attention`: something there needs a look.
    public func value(_ page: SettingsPage) -> (text: String, attention: Bool) {
        switch page {
        case .connection:
            if pinMismatch { return ("Key changed", true) }
            if reachable == false { return ("Can't reach", true) }
            return (serverKind, false)
        case .ringing:
            if pushRegistered == false || alertsRegistered == false { return ("Needs a look", true) }
            return (pushRegistered == true ? "Ready" : "", false)
        case .app:
            return (version.split(separator: " ").first.map(String.init) ?? "", false)
        case .quietHours:
            return (quietHours ?? "", false)
        case .assistant:
            guard let r = receptionist?.receptionist else { return ("", false) }
            return (r.enabled ? "After \(ReceptionistRules.seconds(r.answerAfterS))" : "Off", false)
        case .transcripts:
            return (transcripts.map { $0.transcripts.enabled ? "On" : "Off" } ?? "", false)
        case .linkAI:
            return ("", linkAI?.attention == true)
        case .whatsapp:
            return ("", whatsapp?.attention == true)
        case .phones:
            return ("", false)
        case .pixel:
            guard let pixel else {
                return (batteryCare.map { $0.care.enabled ? "Charges to \($0.care.limitPercent)%" : "" } ?? "", false)
            }
            let first = pixel.summary.components(separatedBy: " · ").first ?? pixel.summary
            return (pixel.attention ? "Needs a look" : first, pixel.attention)
        case .server:
            if pinMismatch { return ("Key changed", true) }
            return switch reachable {
            case true?: ("Reachable", false)
            case false?: ("Can't reach", true)
            case nil: ("", false)
            }
        }
    }
}

/// Settings: one searchable directory of links in three groups, This phone · All phones ·
/// Devices & server, each with its current value. Each link opens its page, which says who a
/// change there reaches (`SettingsPageScreen`, and the screens it opens). WhatsApp and Phones
/// show a lock: they open only after the phone's own check.
public struct SettingsScreen: View {
    var state: SettingsUiState
    var actions: SettingsActions
    /// Unfolded: the page open beside the directory.
    var selected: SettingsPage?

    @State private var query = ""

    public init(state: SettingsUiState, actions: SettingsActions, selected: SettingsPage? = nil, query: String = "") {
        self.state = state
        self.actions = actions
        self.selected = selected
        _query = State(initialValue: query)
    }

    public init(
        state: SettingsUiState, onCheckConnection: @escaping () -> Void = {}, onLicences: @escaping () -> Void = {},
        onSignOut: @escaping () -> Void = {}, onContacts: @escaping () -> Void = {}, onChangeAddress: @escaping () -> Void = {},
        onStatus: (() -> Void)? = nil, onQuietHours: @escaping () -> Void = {}, onBatteryCare: @escaping (BatteryCareChange) -> Void = { _ in },
        onTranscripts: @escaping (Bool) -> Void = { _ in }, onReceptionist: @escaping (ReceptionistChange) -> Void = { _ in },
        onDeclineToAssistant: @escaping (Bool) -> Void = { _ in }, onPhones: @escaping () -> Void = {},
        onVocabulary: @escaping () -> Void = {}, onThisPixel: @escaping () -> Void = {}, onLinkAI: @escaping () -> Void = {},
        onWhatsApp: @escaping () -> Void = {}, onPage: @escaping (SettingsPage) -> Void = { _ in },
        selected: SettingsPage? = nil, query: String = ""
    ) {
        var a = SettingsActions()
        a.onCheckConnection = onCheckConnection
        a.onLicences = onLicences
        a.onSignOut = onSignOut
        a.onContacts = onContacts
        a.onChangeAddress = onChangeAddress
        a.onStatus = onStatus
        a.onQuietHours = onQuietHours
        a.onBatteryCare = onBatteryCare
        a.onTranscripts = onTranscripts
        a.onReceptionist = onReceptionist
        a.onDeclineToAssistant = onDeclineToAssistant
        a.onPhones = onPhones
        a.onVocabulary = onVocabulary
        a.onThisPixel = onThisPixel
        a.onLinkAI = onLinkAI
        a.onWhatsApp = onWhatsApp
        a.onPage = onPage
        self.init(state: state, actions: a, selected: selected, query: query)
    }

    private var searching: Bool { !query.trimmingCharacters(in: .whitespaces).isEmpty }

    public var body: some View {
        let sections = SettingsDirectory.sections(state.pages(status: actions.onStatus != nil), query: query)
        List {
            if !searching {
                alerts
            }
            ForEach(sections, id: \.group) { section in
                Section {
                    ForEach(section.pages, id: \.self) { page in
                        link(page)
                        if page == .phones, let message = state.phones?.message {
                            Banner(symbol: "lock.trianglebadge.exclamationmark.fill", text: message)
                                .foregroundStyle(LinkColor.onWarnContainer)
                                .listRowBackground(LinkColor.warnContainer)
                        }
                    }
                } header: {
                    HStack(alignment: .firstTextBaseline) {
                        Text(section.group.title)
                            .font(.headline)
                            .foregroundStyle(LinkColor.onSurface)
                        Spacer()
                        Text(section.group.aside(deviceName: state.deviceName))
                            .font(.footnote)
                            .foregroundStyle(LinkColor.onSurfaceVariant)
                            .lineLimit(1)
                    }
                    .textCase(nil)
                    .accessibilityElement(children: .combine)
                    .accessibilityAddTraits(.isHeader)
                }
                .listRowBackground(LinkColor.groupedRow)
            }
        }
        .listStyle(.insetGrouped)
        .linkGroupedList()
        .overlay {
            if sections.isEmpty {
                ContentUnavailableView.search(text: query)
            }
        }
        .searchable(text: $query, placement: .navigationBarDrawer(displayMode: .always), prompt: SettingsDirectory.searchPrompt)
        .navigationTitle("Settings")
        .tint(LinkColor.primary)
    }

    /// What needs a look before anything else: the server's key changed, this phone paused.
    @ViewBuilder private var alerts: some View {
        if state.pinMismatch || state.paused {
            Section {
                if state.pinMismatch {
                    Banner(
                        symbol: "exclamationmark.shield.fill",
                        title: "Server key changed",
                        text: "Check the connection if this was temporary, or sign out and enroll again."
                    )
                    .foregroundStyle(LinkColor.onErrorContainer)
                    .listRowBackground(LinkColor.errorContainer)
                }
                if state.paused {
                    Banner(symbol: "pause.circle.fill", text: KeypadText.paused)
                        .foregroundStyle(LinkColor.onWarnContainer)
                        .listRowBackground(LinkColor.warnContainer)
                }
            }
        }
    }

    private func link(_ page: SettingsPage) -> some View {
        let on = selected == page
        let value = state.value(page)
        return Button { actions.open(page) } label: {
            HStack(spacing: 12) {
                IconSquare(symbol: Self.symbol(page), colour: Self.colour(page), size: 29)
                VStack(alignment: .leading, spacing: 2) {
                    Text(page.title)
                        .font(on ? .body.weight(.semibold) : .body)
                        .foregroundStyle(on ? LinkColor.primary : LinkColor.onSurface)
                    if searching {
                        Text(page.hint)
                            .font(.footnote)
                            .foregroundStyle(LinkColor.onSurfaceVariant)
                    }
                }
                .layoutPriority(1)
                Spacer(minLength: 8)
                if value.attention {
                    Image(systemName: "exclamationmark.triangle.fill")
                        .foregroundStyle(LinkColor.warn)
                        .accessibilityLabel("Needs a look")
                }
                if page == .phones, state.phones?.checking == true {
                    ProgressView().accessibilityLabel("Checking it's you")
                } else if page.locked {
                    Image(systemName: "lock.fill")
                        .font(.footnote.weight(.semibold))
                        .foregroundStyle(on ? LinkColor.primary : LinkColor.outline)
                        .accessibilityLabel("Asks for Face ID or your passcode")
                }
                if !searching, !value.text.isEmpty {
                    Text(value.text)
                        .font(.subheadline.monospacedDigit())
                        .foregroundStyle(on ? LinkColor.primary : LinkColor.onSurfaceVariant)
                        .lineLimit(1)
                }
                Image(systemName: "chevron.right")
                    .font(.footnote.weight(.semibold))
                    .foregroundStyle(on ? LinkColor.primary : LinkColor.outline)
                    .accessibilityHidden(true)
            }
            .padding(.vertical, 1)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .disabled(page == .phones && state.phones?.checking == true)
        .listRowBackground(on ? LinkColor.primaryContainer : LinkColor.groupedRow)
        .accessibilityElement(children: .combine)
        .accessibilityLabel(page.title)
        .accessibilityValue(value.text)
        .accessibilityHint(page.locked ? "Asks for Face ID or your passcode, then opens \(page.title)" : "Opens \(page.title)")
        .accessibilityAddTraits(on ? [.isSelected, .isButton] : .isButton)
        .probe("settings \(page.rawValue)")
    }

    /// Each link's icon, as the design's tiles; never green (green means answering a call).
    static func symbol(_ page: SettingsPage) -> String {
        switch page {
        case .connection: "wifi"
        case .ringing: "bell.fill"
        case .app: "slider.horizontal.3"
        case .quietHours: "moon.fill"
        case .assistant: CallSymbol.assistant
        case .transcripts: "text.bubble"
        case .linkAI: "sparkles"
        case .whatsapp: "bubble.left.and.bubble.right.fill"
        case .phones: "ipad.and.iphone"
        case .pixel: "smartphone"
        case .server: "server.rack"
        }
    }

    static func colour(_ page: SettingsPage) -> Color {
        switch page {
        case .connection, .phones: Color(uiColor: .systemBlue)
        case .ringing: Color(uiColor: .systemRed)
        case .app: Color(uiColor: .systemGray)
        case .quietHours: Color(rgb: 0x5B55D9)
        case .assistant: Color(rgb: 0xAF48DB)
        case .transcripts: Color(rgb: 0x19A5BD)
        case .linkAI: Color(rgb: 0x3475EF)
        case .whatsapp: LinkColor.wa
        case .pixel: Color(rgb: 0x0089A8)
        case .server: Color(rgb: 0x6662CF)
        }
    }
}

/// One of Settings' own pages, its scope said at the top (folded in the navigation bar,
/// unfolded in the pane's bar) and, for a shared one, at the bottom.
public struct SettingsPageScreen: View {
    var page: SettingsPage
    var state: SettingsUiState
    var actions: SettingsActions

    @State private var askingSuggestions = false

    public init(page: SettingsPage, state: SettingsUiState, actions: SettingsActions = SettingsActions(), askingSuggestions: Bool = false) {
        _askingSuggestions = State(initialValue: askingSuggestions)
        self.page = page
        self.state = state
        self.actions = actions
    }

    public var body: some View {
        List {
            switch page {
            case .connection: connection
            case .ringing: ringing
            case .app: app
            case .assistant:
                if let r = state.receptionist { receptionistSections(r) }
            case .transcripts:
                if let t = state.transcripts { transcriptsSection(t) }
            case .pixel: pixel
            case .quietHours, .linkAI, .whatsapp, .phones, .server: EmptyView()
            }
            if page.scope.notice != nil {
                Section { SettingsNotice(scope: page.scope) }
                    .listRowBackground(Color.clear)
                    .listRowInsets(EdgeInsets(top: 0, leading: 16, bottom: 0, trailing: 16))
            }
        }
        .listStyle(.insetGrouped)
        .linkGroupedList()
        .navigationTitle(page.title)
        .tint(LinkColor.primary)
        .alert(WhatsAppText.suggestionsConfirmTitle, isPresented: $askingSuggestions) {
            Button("Cancel", role: .cancel) {}
            Button(WhatsAppText.suggestionsTurnOn) { actions.onWhatsAppReplies(true) }
        } message: {
            Text(WhatsAppText.suggestionsConfirmBody)
        }
    }

    private func chevron() -> some View {
        Image(systemName: "chevron.right")
            .font(.footnote.weight(.semibold))
            .foregroundStyle(LinkColor.outline)
            .accessibilityHidden(true)
    }

    // MARK: Connection

    /// How this iPhone reaches Link: the address it uses, and the line's checks.
    @ViewBuilder private var connection: some View {
        Section {
            SettingsSummary(
                symbol: "wifi", colour: SettingsScreen.colour(.connection),
                title: state.pinMismatch ? "Server key changed" : state.reachable == false ? "Can't reach Link" : state.reachable == true ? "Connected" : "Checking…",
                text: "\(state.serverHost) · \(state.serverKind)"
            )
        }
        .listRowBackground(LinkColor.groupedRow)
        if state.pinMismatch {
            Section {
                Banner(symbol: "exclamationmark.shield.fill", title: "Server key changed", text: "Check the connection if this was temporary, or sign out and enroll again.")
                    .foregroundStyle(LinkColor.onErrorContainer)
            }
            .listRowBackground(LinkColor.errorContainer)
        }
        if state.paused {
            Section {
                Banner(symbol: "pause.circle.fill", text: KeypadText.paused)
                    .foregroundStyle(LinkColor.onWarnContainer)
            }
            .listRowBackground(LinkColor.warnContainer)
        }
        Section {
            Button(action: actions.onChangeAddress) {
                SettingsRow(symbol: "network", title: "Server address", subtitle: state.serverKind) { chevron() }
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Change server address")
            .accessibilityValue(state.serverKind)
        } header: {
            Text("Server address")
        } footer: {
            Text("This only changes how this iPhone reaches the same Link server.")
        }
        .listRowBackground(LinkColor.groupedRow)
        Section {
            SettingsRow(symbol: "link", title: "Link server", subtitle: SettingsText.serverLine(host: state.serverHost, reachable: state.reachable, pinMismatch: state.pinMismatch)) {
                CheckMark(ok: state.pinMismatch ? false : state.reachable)
            }
            SettingsRow(symbol: "phone.fill", title: "Calling", subtitle: state.sipLine) {
                CheckMark(ok: state.sipOk)
            }
            Button(action: actions.onCheckConnection) {
                BusyLabel(busy: state.checking, text: state.checking ? "Checking…" : "Check connection", symbol: "arrow.clockwise")
            }
            .disabled(state.checking)
        } header: {
            Text("Connection check")
        }
        .listRowBackground(LinkColor.groupedRow)
    }

    // MARK: Ringing & alerts

    /// Whether this iPhone rings and gets texts and line alerts, and what its Decline does.
    @ViewBuilder private var ringing: some View {
        Section {
            SettingsRow(symbol: "bell.fill", title: "Incoming calls", subtitle: SettingsText.pushLine(state.pushRegistered)) {
                CheckMark(ok: state.pushRegistered)
            }
            SettingsRow(symbol: "message.fill", title: "Texts and line alerts", subtitle: SettingsText.alertsLine(state.alertsRegistered)) {
                CheckMark(ok: state.alertsRegistered)
            }
        } header: {
            Text("Ringing")
        } footer: {
            Text("Calls ring through CallKit, as any iPhone call. Check connection under Connection checks these again.")
        }
        .listRowBackground(LinkColor.groupedRow)
        if let r = state.receptionist, r.receptionist.available {
            Section {
                Toggle(isOn: Binding(get: { r.declineToAssistant }, set: { actions.onDeclineToAssistant($0) })) {
                    SettingsRow(symbol: "phone.down", title: ReceptionistRules.declineTitle, subtitle: ReceptionistRules.declineLine(r.declineToAssistant))
                }
                .accessibilityValue(r.declineToAssistant ? "On" : "Off")
                .probe("decline to assistant")
            } header: {
                Text("When you decline")
            } footer: {
                Text("Only this iPhone's Decline. A connected headset or CarPlay works as usual.")
            }
            .listRowBackground(LinkColor.groupedRow)
        }
    }

    // MARK: App preferences

    @ViewBuilder private var app: some View {
        Section {
            SettingsRow(symbol: "person.crop.circle", title: "Contacts", subtitle: SettingsText.contactsLine(state.contacts)) {
                switch state.contacts {
                case .granted:
                    CheckMark(ok: true)
                case .limited:
                    Button("Change", action: actions.onContacts)
                        .buttonStyle(.bordered)
                        .buttonBorderShape(.capsule)
                        .accessibilityLabel("Change which contacts Link can read")
                case .denied:
                    Button("Settings", action: actions.onContacts)
                        .buttonStyle(.bordered)
                        .buttonBorderShape(.capsule)
                        .accessibilityLabel("Open Settings to allow contacts")
                case .undetermined:
                    Button("Allow", action: actions.onContacts)
                        .buttonStyle(.bordered)
                        .buttonBorderShape(.capsule)
                        .accessibilityLabel("Allow contacts")
                }
            }
        } header: {
            Text("Permissions")
        } footer: {
            Text("Read on this iPhone only: names never leave it.")
        }
        .listRowBackground(LinkColor.groupedRow)

        if let replies = state.whatsappReplies {
            Section {
                // Turning them on asks first because they send the open chat's
                // recent texts to OpenAI.
                Toggle(isOn: Binding(get: { replies }, set: { on in if on { askingSuggestions = true } else { actions.onWhatsAppReplies(false) } })) {
                    SettingsRow(symbol: "sparkles", title: WhatsAppText.suggestionsTitle, subtitle: WhatsAppText.suggestionsSubtitle)
                }
                .accessibilityValue(replies ? "On" : "Off")
            } header: {
                Text("WhatsApp on this phone")
            } footer: {
                if state.whatsappRepliesAskAgain && !replies {
                    Text(WhatsAppText.suggestionsAskAgain + "\n\n" + WhatsAppText.suggestionsFooter)
                } else {
                    Text(WhatsAppText.suggestionsFooter)
                }
            }
            .listRowBackground(LinkColor.groupedRow)
        }

        Section {
            Button(action: actions.onLicences) {
                SettingsRow(symbol: "info.circle", title: "Version \(state.version)", subtitle: "Open-source licences") { chevron() }
            }
            .buttonStyle(.plain)
        } header: {
            Text("About")
        }
        .listRowBackground(LinkColor.groupedRow)

        Section {
            SettingsRow(symbol: "iphone", title: state.deviceName, subtitle: state.enrolledOn.isEmpty ? nil : "Enrolled \(state.enrolledOn)")
            SettingsRow(symbol: "number", title: "Device ID", subtitle: state.deviceId, monospaced: true)
            Button(role: .destructive, action: actions.onSignOut) {
                Label("Sign out", systemImage: "rectangle.portrait.and.arrow.right")
                    .foregroundStyle(LinkColor.error)
            }
        } header: {
            Text("Account")
        }
        .listRowBackground(LinkColor.groupedRow)
    }

    // MARK: Pixel Gateway

    @ViewBuilder private var pixel: some View {
        if let pixel = state.pixel {
            Section {
                Button(action: actions.onThisPixel) {
                    SettingsRow(symbol: "smartphone", title: PixelRules.title, subtitle: pixel.summary) {
                        if pixel.attention {
                            Image(systemName: "exclamationmark.triangle.fill")
                                .foregroundStyle(LinkColor.warn)
                                .accessibilityLabel("Needs a look")
                        }
                        chevron()
                    }
                }
                .buttonStyle(.plain)
                .accessibilityLabel(PixelRules.title)
                .accessibilityValue(pixel.summary)
                .accessibilityHint("Opens This Pixel")
                .probe("this pixel")
            } header: {
                Text("Managed on the Pixel")
            }
            .listRowBackground(LinkColor.groupedRow)
        }
        if let battery = state.batteryCare {
            batterySection(battery)
        }
    }

    /// Pixel battery: "Limit charging" and, while on, the level it stops at; one line why.
    private func batterySection(_ battery: BatteryCareUiState) -> some View {
        Section {
            Toggle(isOn: Binding(get: { battery.care.enabled }, set: { actions.onBatteryCare(.enabled($0)) })) {
                SettingsRow(symbol: "battery.75percent", title: BatteryCareText.limit, subtitle: BatteryCareRules.summary(battery.care))
            }
            .disabled(battery.saving)
            .accessibilityValue(battery.care.enabled ? "On" : "Off")
            if battery.care.enabled {
                Picker(selection: Binding(get: { battery.care.limitPercent }, set: { actions.onBatteryCare(.limit($0)) })) {
                    ForEach(BatteryCareRules.levels, id: \.self) { level in
                        Text("\(level)%").tag(level)
                    }
                } label: {
                    SettingsRow(symbol: "bolt.badge.checkmark", title: BatteryCareText.level)
                }
                .pickerStyle(.menu)
                .disabled(battery.saving)
                .accessibilityLabel(BatteryCareText.level)
                .accessibilityValue("\(battery.care.limitPercent) percent")
            }
            if let error = battery.error {
                Text(error)
                    .font(.subheadline)
                    .foregroundStyle(LinkColor.error)
                    .accessibilityLabel("Error: \(error)")
            }
        } header: {
            HStack {
                Text(BatteryCareText.title)
                if battery.saving {
                    Spacer()
                    ProgressView().controlSize(.small).accessibilityLabel("Saving")
                }
            }
        } footer: {
            Text(BatteryCareRules.why)
        }
        .listRowBackground(LinkColor.groupedRow)
        .animation(.default, value: battery.care.enabled)
    }

    // MARK: Transcripts

    /// One switch, kept on Link for every phone like quiet hours, the plain lines on what it
    /// does, and the vocabulary.
    private func transcriptsSection(_ t: TranscriptsUiState) -> some View {
        Section {
            Toggle(isOn: Binding(get: { t.transcripts.enabled }, set: { actions.onTranscripts($0) })) {
                SettingsRow(symbol: "text.bubble", title: TranscriptRules.switchTitle, subtitle: TranscriptRules.switchLine(t.transcripts))
            }
            .disabled(t.saving)
            .accessibilityValue(t.transcripts.enabled ? "On" : "Off")
            if let error = t.error {
                Text(error)
                    .font(.subheadline)
                    .foregroundStyle(LinkColor.error)
                    .accessibilityLabel("Error: \(error)")
            }
            if let vocabulary = t.vocabulary {
                Button(action: actions.onVocabulary) {
                    SettingsRow(symbol: "character.book.closed", title: VocabularyRules.row, subtitle: vocabulary) { chevron() }
                }
                .buttonStyle(.plain)
                .accessibilityLabel(VocabularyRules.row)
                .accessibilityValue(vocabulary)
                .accessibilityHint("Opens your vocabulary for transcripts")
            }
        } header: {
            HStack {
                Text(TranscriptRules.section)
                if t.sending {
                    Spacer()
                    ProgressView().controlSize(.small).accessibilityLabel("Saving")
                }
            }
        } footer: {
            Text(TranscriptRules.how)
        }
        .listRowBackground(LinkColor.groupedRow)
    }

    // MARK: Assistant

    /// The switch and, while on, when it answers; suspected spam; and at night, whether it
    /// answers during quiet hours (also on Quiet hours' page).
    @ViewBuilder private func receptionistSections(_ r: ReceptionistUiState) -> some View {
        Section {
            Toggle(isOn: Binding(get: { r.receptionist.enabled }, set: { actions.onReceptionist(.enabled($0)) })) {
                SettingsRow(symbol: CallSymbol.assistant, title: ReceptionistRules.switchTitle, subtitle: ReceptionistRules.switchLine(r.receptionist))
            }
            .disabled(r.saving)
            .accessibilityValue(r.receptionist.enabled ? "On" : "Off")
            if let error = r.error {
                Text(error)
                    .font(.subheadline)
                    .foregroundStyle(LinkColor.error)
                    .accessibilityLabel("Error: \(error)")
            }
        } header: {
            HStack {
                Text(ReceptionistRules.section)
                if r.sending {
                    Spacer()
                    ProgressView().controlSize(.small).accessibilityLabel("Saving")
                }
            }
        }
        .listRowBackground(LinkColor.groupedRow)
        Section {
            // Shown while off too, dimmed: Link keeps it for the next time it is on.
            VStack(alignment: .leading, spacing: 4) {
                Picker(selection: Binding(get: { r.receptionist.answerAfterS }, set: { actions.onReceptionist(.answerAfter($0)) })) {
                    ForEach(ReceptionistRules.delays, id: \.self) { s in
                        Text(ReceptionistRules.seconds(s)).tag(s)
                    }
                } label: {
                    SettingsRow(symbol: "timer", title: ReceptionistRules.answerAfterTitle)
                }
                .pickerStyle(.menu)
                .accessibilityLabel(ReceptionistRules.answerAfterTitle)
                .accessibilityValue("\(r.receptionist.answerAfterS) seconds")
                Text(ReceptionistRules.answerAfterLine)
                    .font(.subheadline)
                    .foregroundStyle(LinkColor.onSurfaceVariant)
                    .padding(.leading, 44)
            }
            .disabled(r.saving || !r.receptionist.enabled)
            // Shared by every phone, and works whether or not the assistant answers by itself;
            // only a Link that sends it has it (contract 4.19).
            if let spam = r.receptionist.spamToAssistant {
                Toggle(isOn: Binding(get: { spam }, set: { actions.onReceptionist(.spamToAssistant($0)) })) {
                    SettingsRow(symbol: "exclamationmark.shield", title: SpamRules.switchTitle, subtitle: SpamRules.switchLine)
                }
                .disabled(r.saving)
                .accessibilityValue(spam ? "On" : "Off")
                .probe("spam to assistant")
            }
        } header: {
            Text("Answering")
        } footer: {
            Text(ReceptionistRules.how)
        }
        .listRowBackground(LinkColor.groupedRow)
        Section {
            Toggle(isOn: Binding(get: { r.receptionist.duringQuietHours }, set: { actions.onReceptionist(.duringQuietHours($0)) })) {
                SettingsRow(symbol: "moon", title: ReceptionistRules.quietHoursTitle, subtitle: ReceptionistRules.quietHoursLine(r.receptionist))
            }
            .disabled(r.saving || !r.receptionist.enabled)
            .accessibilityValue(r.receptionist.duringQuietHours ? "On" : "Off")
            if state.quietHours != nil {
                Button(action: actions.onQuietHours) {
                    SettingsRow(symbol: "moon.fill", title: QuietHoursText.title, subtitle: state.quietHours) { chevron() }
                }
                .buttonStyle(.plain)
                .accessibilityLabel(QuietHoursText.title)
                .accessibilityValue(state.quietHours ?? "")
                .accessibilityHint("Opens Quiet hours")
            }
        } header: {
            Text("At night")
        }
        .listRowBackground(LinkColor.groupedRow)
    }
}

/// The top of a Settings page: a large tile, what it is and how it is now.
struct SettingsSummary: View {
    var symbol: String
    var colour: Color
    var title: String
    var text: String

    var body: some View {
        HStack(spacing: 14) {
            IconSquare(symbol: symbol, colour: colour, size: 44)
            VStack(alignment: .leading, spacing: 3) {
                Text(title).font(.title3.weight(.semibold)).foregroundStyle(LinkColor.onSurface)
                Text(text).font(.subheadline).foregroundStyle(LinkColor.onSurfaceVariant)
            }
            Spacer(minLength: 0)
        }
        .padding(.vertical, 6)
        .accessibilityElement(children: .combine)
    }
}

/// Settings › Assistant: the receptionist as Link has it, with a change on its way made on it.
public struct ReceptionistUiState: Sendable, Equatable {
    public var receptionist: Receptionist
    /// A change is on its way (in any group): the controls are off.
    public var saving: Bool
    /// This section's own change is on its way: the spinner shows.
    public var sending: Bool
    public var error: String?
    /// This iPhone's own choice: Decline sends the call to the assistant. Shown only while Link
    /// can run it (`available`).
    public var declineToAssistant: Bool

    public init(receptionist: Receptionist, saving: Bool = false, sending: Bool = false, error: String? = nil, declineToAssistant: Bool = true) {
        self.receptionist = receptionist
        self.saving = saving
        self.sending = sending
        self.error = error
        self.declineToAssistant = declineToAssistant
    }
}

public enum BatteryCareText {
    public static let title = "Pixel battery"
    public static let limit = "Limit charging"
    public static let level = "Stop charging at"
}

struct SettingsRow<Trailing: View>: View {
    var symbol: String
    var title: String
    var subtitle: String?
    var monospaced = false
    @ViewBuilder var trailing: Trailing

    var body: some View {
        HStack(spacing: 14) {
            IconSquare(symbol: symbol, colour: Self.colour(symbol))
            VStack(alignment: .leading, spacing: 2) {
                Text(title).font(.body).foregroundStyle(LinkColor.onSurface)
                if let subtitle {
                    Text(subtitle)
                        .font(monospaced ? .subheadline.monospaced() : .subheadline)
                        .foregroundStyle(LinkColor.onSurfaceVariant)
                        .textSelection(.enabled)
                }
            }
            Spacer(minLength: 8)
            trailing
        }
        .padding(.vertical, 2)
        .contentShape(Rectangle())
        .accessibilityElement(children: .combine)
    }
}

extension SettingsRow {
    /// The row's icon square colour, as iPhone Settings colours its rows: grey for this phone
    /// and its ids, blue for the connection and calling, red for problems and hanging up,
    /// purple for the assistant and transcripts, indigo for quiet hours, orange for words and
    /// timers. Never green: green means answering a call.
    static func colour(_ symbol: String) -> Color {
        switch symbol {
        case "link", "network", "phone.fill", "phone.connection", "gauge.with.dots.needle.33percent", "server.rack",
             "dot.radiowaves.left.and.right", "person.crop.circle.badge.checkmark", "lock.fill":
            Color(uiColor: .systemBlue)
        case "message.fill", "clock.arrow.circlepath", "clock", "internaldrive", "arrow.clockwise": Color(uiColor: .systemTeal)
        case "bubble.left.and.bubble.right.fill": LinkColor.wa
        case "bell.fill", "exclamationmark.shield", "phone.down", "waveform.path.ecg", "hand.raised.fill",
             "exclamationmark.triangle.fill":
            Color(uiColor: .systemRed)
        case "moon", "moon.fill": Color(uiColor: .systemIndigo)
        case "sparkles", "text.bubble": Color(uiColor: .systemPurple)
        case "character.book.closed", "timer", "dollarsign.circle", "bolt.badge.checkmark", "battery.75percent",
             "thermometer.medium", "star", "person.crop.circle.badge.questionmark":
            Color(uiColor: .systemOrange)
        default: Color(uiColor: .systemGray)
        }
    }
}

/// A Settings row's icon: a white symbol on a coloured rounded square, as in iPhone Settings.
struct IconSquare: View {
    var symbol: String
    var colour: Color
    var size: CGFloat = 30

    var body: some View {
        RoundedRectangle(cornerRadius: size * 0.24, style: .continuous)
            .fill(colour)
            .frame(width: size, height: size)
            .overlay {
                Image(systemName: symbol)
                    .symbolVariant(.fill)
                    .font(.system(size: size * 0.53, weight: .semibold))
                    .foregroundStyle(.white)
            }
            .accessibilityHidden(true)
    }
}

extension SettingsRow where Trailing == EmptyView {
    init(symbol: String, title: String, subtitle: String? = nil, monospaced: Bool = false) {
        self.init(symbol: symbol, title: title, subtitle: subtitle, monospaced: monospaced) { EmptyView() }
    }
}

// MARK: - Dialogs, shown as sheets over the home screens

/// "Sign out of Link?", with a spinner while the server revokes the phone.
public struct SignOutSheet: View {
    var busy: Bool
    var onCancel: () -> Void
    var onSignOut: () -> Void

    public init(busy: Bool, onCancel: @escaping () -> Void = {}, onSignOut: @escaping () -> Void = {}) {
        self.busy = busy
        self.onCancel = onCancel
        self.onSignOut = onSignOut
    }

    public var body: some View {
        DialogSheet(title: "Sign out of Link?") {
            Text("This phone stops ringing for your mobile number and can't call out until you enroll it again with a new code. Recents and messages saved on this phone are erased.")
        } actions: {
            Button(role: .destructive, action: onSignOut) {
                BusyLabel(busy: busy, text: busy ? "Signing out…" : "Sign out")
            }
            .buttonStyle(WideButtonStyle())
            .tint(LinkColor.error)
            .disabled(busy)
            Button("Cancel", action: onCancel)
                .buttonStyle(WideButtonStyle(prominent: false))
                .disabled(busy)
        }
        .interactiveDismissDisabled(busy)
    }
}

/// Settings › Server address: another address of the same Link server (its home network or
/// Tailscale address). Link picks one by itself (contract 3.1); here a person can switch by
/// hand: typing, then the server's key checked there, then the switch confirmed.
public struct ServerAddressSheet: View {
    var state: AddressChangeState
    var onInput: @MainActor (String) -> Void
    var onUsePrevious: () -> Void
    var onCheck: () -> Void
    var onSwitch: () -> Void
    var onCancel: () -> Void

    public init(
        state: AddressChangeState, onInput: @escaping @MainActor (String) -> Void = { _ in }, onUsePrevious: @escaping () -> Void = {},
        onCheck: @escaping () -> Void = {}, onSwitch: @escaping () -> Void = {}, onCancel: @escaping () -> Void = {}
    ) {
        self.state = state
        self.onInput = onInput
        self.onUsePrevious = onUsePrevious
        self.onCheck = onCheck
        self.onSwitch = onSwitch
        self.onCancel = onCancel
    }

    private var confirming: Bool { state.step == .confirm || state.step == .saving }

    public var body: some View {
        DialogSheet(title: "Change server address") {
            if confirming {
                Text(AddressText.confirm(
                    pinPrefix: state.pinPrefix ?? "", display: state.display ?? "", kindLabel: state.kind?.label ?? ""
                ))
            } else {
                Text(AddressText.automatic)
                    .foregroundStyle(LinkColor.onSurface)
                Text(AddressText.intro)
                VStack(alignment: .leading, spacing: 6) {
                    Text("Address")
                        .font(.footnote)
                        .foregroundStyle(LinkColor.onSurfaceVariant)
                        .accessibilityHidden(true)
                    TextField("100.101.102.103 or link.tailnet.ts.net", text: Binding(get: { state.input }, set: onInput))
                        .keyboardType(.URL)
                        .textContentType(.URL)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                        .submitLabel(.go)
                        .onSubmit { if canCheck { onCheck() } }
                        .foregroundStyle(LinkColor.onSurface)
                        .padding(.horizontal, 14)
                        .frame(minHeight: 48)
                        .background(LinkColor.surfaceContainerHighest, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                        .disabled(state.busy)
                        .accessibilityLabel("Address")
                }
                if let previous = state.previous {
                    Button(action: onUsePrevious) {
                        Label("Use \(previous) again", systemImage: "arrow.uturn.backward")
                    }
                    .buttonStyle(.bordered)
                    .buttonBorderShape(.capsule)
                    .disabled(state.busy)
                }
                if let error = state.error {
                    Text(error)
                        .foregroundStyle(LinkColor.error)
                        .accessibilityLabel("Error: \(error)")
                }
            }
        } actions: {
            if confirming {
                Button(action: onSwitch) {
                    BusyLabel(busy: state.step == .saving, text: state.step == .saving ? "Switching…" : "Switch")
                }
                .buttonStyle(WideButtonStyle())
                .disabled(state.step == .saving)
            } else {
                Button(action: onCheck) {
                    BusyLabel(busy: state.step == .checking, text: state.step == .checking ? "Checking…" : "Check")
                }
                .buttonStyle(WideButtonStyle())
                .disabled(!canCheck)
            }
            Button("Cancel", action: onCancel)
                .buttonStyle(WideButtonStyle(prominent: false))
                .disabled(state.step == .saving)
        }
        .interactiveDismissDisabled(state.step == .saving)
    }

    private var canCheck: Bool {
        state.step == .edit && !state.input.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }
}

/// The server couldn't be reached: erase this phone only, and revoke it on the server later.
public struct OfflineSignOutSheet: View {
    var deviceId: String
    var onCancel: () -> Void
    var onSignOutHere: () -> Void

    public init(deviceId: String, onCancel: @escaping () -> Void = {}, onSignOutHere: @escaping () -> Void = {}) {
        self.deviceId = deviceId
        self.onCancel = onCancel
        self.onSignOutHere = onSignOutHere
    }

    public var body: some View {
        DialogSheet(title: "Sign out on this phone only?") {
            Text("The Link server can't be reached, so it will still list this phone. Link erases everything here; then revoke the phone on the server:")
            CodeBox(text: "link-callsvc device revoke \(deviceId)")
        } actions: {
            Button("Sign out here", role: .destructive, action: onSignOutHere)
                .buttonStyle(WideButtonStyle())
                .tint(LinkColor.error)
            Button("Cancel", action: onCancel)
                .buttonStyle(WideButtonStyle(prominent: false))
        }
    }
}

public enum Licences {
    public static let text = """
    Link is built with:

    • Linphone SDK (Belledonne Communications), GNU Affero General Public License v3, with the libraries it includes under their own licences

    Everything else Link uses is part of iOS.
    """
}

public struct LicencesSheet: View {
    var onClose: () -> Void

    public init(onClose: @escaping () -> Void = {}) {
        self.onClose = onClose
    }

    public var body: some View {
        DialogSheet(title: "Open-source licences") {
            Text(Licences.text)
        } actions: {
            Button("Close", action: onClose)
                .buttonStyle(WideButtonStyle(prominent: false))
        }
    }
}

/// A sheet as tall as its content: a title, the text and the buttons.
struct DialogSheet<Content: View, Actions: View>: View {
    var title: String
    @ViewBuilder var content: Content
    @ViewBuilder var actions: Actions

    @State private var height: CGFloat = 320

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                Text(title)
                    .font(.title2.weight(.semibold))
                    .foregroundStyle(LinkColor.onSurface)
                    .accessibilityAddTraits(.isHeader)
                VStack(alignment: .leading, spacing: 12) { content }
                    .font(.body)
                    .foregroundStyle(LinkColor.onSurfaceVariant)
                VStack(spacing: 10) { actions }
                    .padding(.top, 8)
            }
            .padding(.horizontal, 24)
            .padding(.top, 28)
            .padding(.bottom, 16)
            .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { height = $0 }
        }
        .scrollBounceBehavior(.basedOnSize)
        .presentationDetents([.height(height)])
        .presentationDragIndicator(.visible)
        .tint(LinkColor.primary)
        .presentationBackground(LinkColor.surfaceContainerLow)
    }
}
