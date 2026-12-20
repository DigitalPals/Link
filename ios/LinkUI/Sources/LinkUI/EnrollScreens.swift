import LinkKit
import SwiftUI

// MARK: - Welcome

/// The first screen: Connect at home (find Link on the home Wi-Fi and join with its PIN), or
/// scan the code `link-callsvc enroll` shows, or type it.
public struct WelcomeScreen: View {
    var deviceName: String
    var busy: Bool
    var error: String?
    var onConnectAtHome: () -> Void
    var onScan: () -> Void
    var onEnterCode: () -> Void

    @Environment(\.foldSplit) private var split

    public init(
        deviceName: String, busy: Bool = false, error: String? = nil, onConnectAtHome: @escaping () -> Void = {}, onScan: @escaping () -> Void = {},
        onEnterCode: @escaping () -> Void = {}
    ) {
        self.deviceName = deviceName
        self.busy = busy
        self.error = error
        self.onConnectAtHome = onConnectAtHome
        self.onScan = onScan
        self.onEnterCode = onEnterCode
    }

    public var body: some View {
        Group {
            if split {
                FoldSplit { BrandPane() } right: { column(header: false) }
            } else {
                column(header: true)
            }
        }
        .linkScreen()
    }

    private func column(header: Bool) -> some View {
        ScrollFill(maxWidth: 480) {
            if header {
                LinkMark(size: 60, corner: 18)
                    .padding(.top, 16)
                Text("Link")
                    .font(.largeTitle)
                    .foregroundStyle(LinkColor.onSurface)
                    .padding(.top, 8)
                    .accessibilityAddTraits(.isHeader)
                Text("Your mobile number on this phone, through the Link server at home.")
                    .font(.body)
                    .foregroundStyle(LinkColor.onSurfaceVariant)
                    .multilineTextAlignment(.center)
                    .padding(.top, 8)
            }
            ToneCard(tone: .high) {
                Label {
                    Text(PairingText.welcomeTitle).font(.headline)
                } icon: {
                    Image(systemName: "wifi").foregroundStyle(LinkColor.primary)
                }
                Text(PairingText.welcomeBody)
                    .font(.subheadline)
                    .foregroundStyle(LinkColor.onSurfaceVariant)
                    .padding(.top, 6)
                Button(action: onConnectAtHome) {
                    Label(PairingText.connectAtHome, systemImage: "house.fill")
                }
                .buttonStyle(WideButtonStyle())
                .disabled(busy)
                .padding(.top, 14)
            }
            .padding(.top, header ? 20 : 48)
            ToneCard(tone: .high) {
                Text(PairingText.welcomeCodeIntro).font(.subheadline)
                CodeBox(text: "link-callsvc enroll --name \"\(Self.shellDoubleQuote(deviceName))\"")
                    .padding(.vertical, 8)
                Text("Only scan codes from your server console or a paired phone.").font(.subheadline)
                // Side by side when both fit on one line each, otherwise one above the other.
                ViewThatFits(in: .horizontal) {
                    EqualWidthRow(spacing: 10) {
                        scanButton
                        enterCodeButton
                    }
                    VStack(spacing: 10) {
                        scanButton
                        enterCodeButton
                    }
                }
                .disabled(busy)
                .padding(.top, 12)
            }
            .padding(.top, 12)
            if let error {
                ToneCard(tone: .error) {
                    Banner(symbol: "exclamationmark.circle", text: error)
                }
                .padding(.top, 12)
            }
            Spacer(minLength: 16)
        }
        .padding(.horizontal, 20)
    }

    private var scanButton: some View {
        Button(action: onScan) {
            BusyLabel(busy: busy, text: busy ? "Enrolling…" : "Scan code", symbol: "qrcode.viewfinder").lineLimit(1)
        }
        .buttonStyle(WideButtonStyle(prominent: false))
    }

    private var enterCodeButton: some View {
        Button(action: onEnterCode) {
            Label("Enter code", systemImage: "keyboard").lineLimit(1)
        }
        .buttonStyle(WideButtonStyle(prominent: false))
    }

    static func shellDoubleQuote(_ value: String) -> String {
        var out = ""
        out.reserveCapacity(value.count)
        for ch in value {
            switch ch {
            case "\\", "\"", "$", "`":
                out.append("\\")
                out.append(ch)
            case "\n", "\r":
                out.append(" ")
            default:
                out.append(ch)
            }
        }
        return out
    }
}

/// Confirmation sheet for an external `link://enroll` deep link before contacting the server.
public struct ConfirmEnrollLinkSheet: View {
    var host: String
    var pinPrefix: String
    var onCancel: () -> Void
    var onEnroll: () -> Void

    public init(host: String, pinPrefix: String, onCancel: @escaping () -> Void = {}, onEnroll: @escaping () -> Void = {}) {
        self.host = host
        self.pinPrefix = pinPrefix
        self.onCancel = onCancel
        self.onEnroll = onEnroll
    }

    public var body: some View {
        DialogSheet(title: "Enroll with this server?") {
            Text("Only continue if you opened this enrollment link from your own Link server.")
            ToneCard(tone: .high, padding: 12) {
                Text("Server").font(.footnote).foregroundStyle(LinkColor.onSurfaceVariant)
                Text(host).font(.body.monospaced()).foregroundStyle(LinkColor.onSurface)
                Text("Server pin starts with").font(.footnote).foregroundStyle(LinkColor.onSurfaceVariant).padding(.top, 8)
                Text(pinPrefix)
                    .font(.headline.monospaced())
                    .foregroundStyle(LinkColor.onSurface)
                    .accessibilityLabel("Pin starts with " + pinPrefix.filter { $0 != " " }.map(String.init).joined(separator: " "))
            }
        } actions: {
            Button("Enroll", action: onEnroll)
                .buttonStyle(WideButtonStyle())
            Button("Cancel", action: onCancel)
                .buttonStyle(WideButtonStyle(prominent: false))
        }
    }
}

// MARK: - Enter code by hand

/// The server address and code; then the server's pin, compared before the code is sent.
public struct EnterCodeScreen: View {
    var state: EnterCodeState
    var onAddressChange: @MainActor (String) -> Void
    var onCodeChange: @MainActor (String) -> Void
    var onConnect: () -> Void
    var onPinMatches: () -> Void
    var onPinDifferent: () -> Void

    @Environment(\.foldSplit) private var split
    @FocusState private var focus: Field?

    enum Field { case address, code }

    public init(
        state: EnterCodeState,
        onAddressChange: @escaping @MainActor (String) -> Void = { _ in },
        onCodeChange: @escaping @MainActor (String) -> Void = { _ in },
        onConnect: @escaping () -> Void = {},
        onPinMatches: @escaping () -> Void = {},
        onPinDifferent: @escaping () -> Void = {}
    ) {
        self.state = state
        self.onAddressChange = onAddressChange
        self.onCodeChange = onCodeChange
        self.onConnect = onConnect
        self.onPinMatches = onPinMatches
        self.onPinDifferent = onPinDifferent
    }

    public var body: some View {
        Group {
            if split {
                FoldSplit { BrandPane() } right: { form }
            } else {
                form
            }
        }
        .tint(LinkColor.primary)
        .background(LinkColor.groupedBackground.ignoresSafeArea())
        .navigationTitle("Enter code")
        .navigationBarTitleDisplayMode(.inline)
        .navigationBarBackButtonHidden(state.busy)
    }

    private var form: some View {
        ScrollViewReader { proxy in
            fields
                // The pin check is this step's point: bring it into view above the buttons.
                .onAppear { showPin(proxy) }
                .onChange(of: state.pinPrefix) { showPin(proxy) }
        }
    }

    private func showPin(_ proxy: ScrollViewProxy) {
        guard state.pinPrefix != nil else { return }
        Task { @MainActor in
            await Task.yield()
            withAnimation { proxy.scrollTo(Self.pinSection, anchor: .bottom) }
        }
    }

    private static let pinSection = "pin"

    private var fields: some View {
        Form {
            Section {
                TextField("192.168.30.5", text: Binding(get: { state.address }, set: onAddressChange))
                    .keyboardType(.URL)
                    .textContentType(.URL)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .submitLabel(.next)
                    .focused($focus, equals: .address)
                    .onSubmit { focus = .code }
                    .accessibilityLabel("Server address")
            } header: {
                Text("Server address")
            } footer: {
                Text("Use the address on the server console or a paired phone. Port 8443 is added.")
            }
            .listRowBackground(LinkColor.groupedRow)

            Section {
                TextField("7KQ4-MZ2X-9TPH", text: Binding(get: { state.code }, set: onCodeChange))
                    .font(.body.monospaced())
                    .keyboardType(.asciiCapable)
                    .textInputAutocapitalization(.characters)
                    .autocorrectionDisabled()
                    .submitLabel(.done)
                    .focused($focus, equals: .code)
                    .onSubmit { if state.pinPrefix == nil { onConnect() } }
                    .accessibilityLabel("Enrollment code")
            } header: {
                Text("Enrollment code")
            } footer: {
                Text("Works once and expires after 10 minutes. O and 0, I and 1 count as the same.")
            }
            .listRowBackground(LinkColor.groupedRow)

            if let pin = state.pinPrefix {
                Section {
                    PinCheck(pinPrefix: pin)
                        .id(Self.pinSection)
                }
                .listRowBackground(LinkColor.surfaceContainerHigh)
            }
            if let error = state.error {
                Section {
                    Banner(symbol: "exclamationmark.circle", text: error)
                        .foregroundStyle(LinkColor.onErrorContainer)
                }
                .listRowBackground(LinkColor.errorContainer)
            }
        }
        .disabled(state.busy)
        .scrollContentBackground(.hidden)
        .safeAreaInset(edge: .bottom) { buttons }
    }

    private var buttons: some View {
        VStack(spacing: 10) {
            if state.pinPrefix == nil {
                Button(action: onConnect) { BusyLabel(busy: state.busy, text: "Connect") }
                    .buttonStyle(WideButtonStyle())
                    .disabled(state.busy || state.address.trimmingCharacters(in: .whitespaces).isEmpty || state.code.trimmingCharacters(in: .whitespaces).isEmpty)
            } else {
                // Side by side when they fit, so the pin stays in view on the outer screen.
                ViewThatFits(in: .horizontal) {
                    EqualWidthRow(spacing: 10) {
                        pinDifferent
                        pinMatches
                    }
                    VStack(spacing: 10) {
                        pinMatches
                        pinDifferent
                    }
                }
            }
        }
        .frame(maxWidth: 480)
        .padding(.horizontal, 20)
        .padding(.top, 8)
        .padding(.bottom, 12)
        .frame(maxWidth: .infinity)
        .background(LinkColor.groupedBackground.opacity(0.96))
    }

    private var pinMatches: some View {
        Button(action: onPinMatches) { BusyLabel(busy: state.busy, text: "Key matches, enroll") }
            .buttonStyle(WideButtonStyle())
            .disabled(state.busy)
    }

    private var pinDifferent: some View {
        Button(action: onPinDifferent) { Text("Key is different") }
            .buttonStyle(WideButtonStyle(prominent: false))
            .disabled(state.busy)
    }
}

/// Compare the server key before sending a code entered by hand.
struct PinCheck: View {
    var pinPrefix: String

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            Label {
                Text("Check the server first").font(.headline)
            } icon: {
                Image(systemName: "checkmark.shield.fill").foregroundStyle(LinkColor.primary)
            }
            .foregroundStyle(LinkColor.onSurface)
            Text(PairingText.keyLabel)
                .font(.subheadline)
                .foregroundStyle(LinkColor.onSurfaceVariant)
                .padding(.top, 8)
            Text(pinPrefix)
                .font(.title2.monospaced())
                .foregroundStyle(LinkColor.onSurface)
                .padding(.top, 4)
                .accessibilityLabel("Server key " + pinPrefix.filter { $0 != " " }.map(String.init).joined(separator: " "))
            Text("Compare all 12 characters with the server console or a paired phone. The code is only sent after you confirm.")
                .font(.subheadline)
                .foregroundStyle(LinkColor.onSurfaceVariant)
                .padding(.top, 8)
        }
        .padding(.vertical, 6)
    }
}

// MARK: - Before the first call

/// A permission on the "Before the first call" screen.
public enum PermissionItem: String, CaseIterable, Sendable {
    case notifications, microphone, contacts

    var title: String {
        switch self {
        case .notifications: "Notifications"
        case .microphone: "Microphone"
        case .contacts: "Contacts"
        }
    }

    var subtitle: String {
        switch self {
        case .notifications: "Missed calls, texts and line alerts"
        case .microphone: "So callers can hear you"
        case .contacts: "Optional: names instead of numbers"
        }
    }

    var symbol: String {
        switch self {
        case .notifications: "bell.fill"
        case .microphone: "mic.fill"
        case .contacts: "person.crop.circle"
        }
    }

    /// Link works without it (Contacts).
    public var optional: Bool { self == .contacts }
}

public struct PermissionsUiState: Sendable, Equatable {
    public var permissions: LinkPermissions
    /// "iPhone Duo", from the enroll response.
    public var enrolledAs: String?
    /// `push.registered`; nil while unknown.
    public var pushReady: Bool?
    /// The one-off SIP REGISTER at enrollment; nil while it runs.
    public var sipChecked: Bool?

    public init(permissions: LinkPermissions, enrolledAs: String? = nil, pushReady: Bool? = nil, sipChecked: Bool? = nil) {
        self.permissions = permissions
        self.enrolledAs = enrolledAs
        self.pushReady = pushReady
        self.sipChecked = sipChecked
    }

    func state(_ item: PermissionItem) -> PermissionState {
        switch item {
        case .notifications: permissions.notifications
        case .microphone: permissions.microphone
        case .contacts: permissions.contacts
        }
    }

    /// "Push ready · SIP account checked".
    var enrolledDetail: String {
        let push = switch pushReady {
        case true?: "Push ready"
        case false?: "Push not set up"
        case nil: "Checking push…"
        }
        let sip = switch sipChecked {
        case true?: "SIP account checked"
        case false?: "SIP account check failed"
        case nil: "Checking SIP account…"
        }
        return "\(push) · \(sip)"
    }
}

/// After enrolling (and from the keypad's reminder): microphone and notifications, and the
/// optional contacts.
public struct PermissionsScreen: View {
    var state: PermissionsUiState
    var onAllow: (PermissionItem) -> Void
    var onLater: () -> Void
    var onDone: () -> Void

    public init(state: PermissionsUiState, onAllow: @escaping (PermissionItem) -> Void = { _ in }, onLater: @escaping () -> Void = {}, onDone: @escaping () -> Void = {}) {
        self.state = state
        self.onAllow = onAllow
        self.onLater = onLater
        self.onDone = onDone
    }

    public var body: some View {
        FoldAware {
            ScrollFill(maxWidth: 560, alignment: .leading) {
                Text("Before the first call")
                    .font(.largeTitle.weight(.bold))
                    .foregroundStyle(LinkColor.onSurface)
                    .accessibilityAddTraits(.isHeader)
                    .padding(.top, 28)
                Text("Link works like the phone app only with the first two. Contacts are optional and stay on this iPhone. You can change them later in Settings.")
                    .font(.subheadline)
                    .foregroundStyle(LinkColor.onSurfaceVariant)
                    .padding(.top, 8)
                VStack(spacing: 0) {
                    ForEach(Array(PermissionItem.allCases.enumerated()), id: \.element) { index, item in
                        if index > 0 { Divider().padding(.leading, 56) }
                        row(item)
                    }
                }
                .background(LinkColor.groupedRow, in: RoundedRectangle(cornerRadius: 20, style: .continuous))
                .padding(.top, 20)
                if let name = state.enrolledAs {
                    let allOk = state.pushReady == true && state.sipChecked == true
                    ToneCard(tone: allOk ? .ok : .high) {
                        Banner(symbol: allOk ? "checkmark.circle.fill" : "exclamationmark.circle", title: "Enrolled as \(name)", text: state.enrolledDetail)
                    }
                    .padding(.top, 14)
                }
                Spacer(minLength: 24)
                HStack(spacing: 12) {
                    Button("Later", action: onLater)
                        .buttonStyle(WideButtonStyle(prominent: false))
                    Button("Done", action: onDone)
                        .buttonStyle(WideButtonStyle())
                }
                .padding(.bottom, 16)
            }
            .padding(.horizontal, 20)
        }
        .background(LinkColor.groupedBackground.ignoresSafeArea())
        .tint(LinkColor.primary)
    }

    private func row(_ item: PermissionItem) -> some View {
        let value = state.state(item)
        return HStack(spacing: 14) {
            Image(systemName: item.symbol)
                .font(.body)
                .foregroundStyle(LinkColor.onSurfaceVariant)
                .frame(width: 28)
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 2) {
                Text(item.title).font(.body).foregroundStyle(LinkColor.onSurface)
                Text(value == .denied ? (item.optional ? "Not allowed: Link shows numbers" : "Not allowed: turn it on in Settings")
                     : value == .limited ? "The contacts you picked" : item.subtitle)
                    .font(.subheadline)
                    .foregroundStyle(LinkColor.onSurfaceVariant)
            }
            Spacer(minLength: 8)
            switch value {
            case .granted:
                Image(systemName: "checkmark.circle.fill")
                    .font(.title3)
                    .foregroundStyle(LinkColor.ok)
                    .accessibilityLabel("Allowed")
            case .limited:
                Button("Change") { onAllow(item) }
                    .buttonStyle(.bordered)
                    .buttonBorderShape(.capsule)
                    .accessibilityLabel("Change which contacts Link can read")
            case .undetermined:
                Button("Allow") { onAllow(item) }
                    .buttonStyle(.bordered)
                    .buttonBorderShape(.capsule)
                    .accessibilityLabel("Allow \(item.title.lowercased())")
            case .denied:
                Button("Settings") { onAllow(item) }
                    .buttonStyle(.bordered)
                    .buttonBorderShape(.capsule)
                    .accessibilityLabel("Open Settings to allow \(item.title.lowercased())")
            }
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 12)
        .frame(minHeight: 64)
    }
}

// MARK: - Notices

/// The server revoked this phone (a 401); its credentials are gone.
public struct SignedOutScreen: View {
    var onEnrollAgain: () -> Void

    public init(onEnrollAgain: @escaping () -> Void = {}) {
        self.onEnrollAgain = onEnrollAgain
    }

    public var body: some View {
        Notice(
            symbol: "rectangle.portrait.and.arrow.right",
            container: LinkColor.errorContainer,
            content: LinkColor.onErrorContainer,
            title: "This phone was signed out",
            text: "The Link server no longer accepts this phone: it was revoked there. Its saved credentials have been erased."
        ) {
            Button(action: onEnrollAgain) {
                Label("Enroll again", systemImage: "wifi")
            }
            .buttonStyle(WideButtonStyle())
        }
    }
}

/// The iPhone restarted and hasn't been unlocked since: the Keychain can't be read yet.
public struct LockedScreen: View {
    public init() {}

    public var body: some View {
        Notice(
            symbol: "lock.fill",
            container: LinkColor.primaryContainer,
            content: LinkColor.onPrimaryContainer,
            title: "Unlock your iPhone",
            text: "Link can't read its saved credentials until this iPhone has been unlocked once since it restarted. Unlock it to use Link."
        ) {
            EmptyView()
        }
    }
}

/// A big avatar, a title and a paragraph, with an optional button at the bottom.
struct Notice<Actions: View>: View {
    var symbol: String
    var container: Color
    var content: Color
    var title: String
    var text: String
    @ViewBuilder var actions: Actions

    var body: some View {
        FoldAware {
            ScrollFill(maxWidth: 480) {
                Spacer(minLength: 40).frame(maxHeight: 110)
                BigAvatar(symbol: symbol, container: container, content: content)
                Text(title)
                    .font(.title.weight(.semibold))
                    .foregroundStyle(LinkColor.onSurface)
                    .multilineTextAlignment(.center)
                    .padding(.top, 28)
                    .accessibilityAddTraits(.isHeader)
                Text(text)
                    .font(.body)
                    .foregroundStyle(LinkColor.onSurfaceVariant)
                    .multilineTextAlignment(.center)
                    .padding(.top, 12)
                Spacer(minLength: 32)
                actions.padding(.bottom, 20)
            }
            .padding(.horizontal, 32)
        }
        .linkScreen()
    }
}
