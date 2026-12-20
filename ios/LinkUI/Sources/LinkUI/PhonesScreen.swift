import CoreImage
import CoreImage.CIFilterBuiltins
import LinkKit
import SwiftUI
import UIKit

public enum PhonesText {
    public static let title = "Phones"
    public static let rowSubtitle = "Add, rename, disable or remove phones"
    public static let footnote = "Every phone here rings for your number. A disabled phone needs to be enabled again. A removed phone must pair again."
    public static let thisPhoneNote = "This is the phone you're using. To disable or remove it, use another phone, or sign out in App preferences."
    public static let removeTitle = "Remove this phone?"
    public static let removeText = "It stops working at once. To use Link again, it must pair again."
    public static let addIntro = "Make a code here, then scan it with Link on the new phone. Only on home Wi-Fi."
    /// A code tried away from home, or with Tailscale on, is used up: say so before it is scanned.
    public static let scanHint =
        "On the new phone, open Link and scan this code, or enter the code and the server address. The new phone must be on the home Wi-Fi (without Tailscale)."
    public static let hidden = "Hidden while Link isn't in front"
}

/// One phone as Phones lists it.
public struct PhoneRow: Sendable, Equatable, Identifiable {
    public var id: String
    public var name: String
    /// "iPhone · 0.1.0 (1) · Seen 02:58".
    public var line: String
    /// `ios` or `android`.
    public var platform: String
    public var enabled: Bool
    public var thisDevice: Bool

    public init(id: String, name: String, line: String, platform: String, enabled: Bool, thisDevice: Bool) {
        self.id = id
        self.name = name
        self.line = line
        self.platform = platform
        self.enabled = enabled
        self.thisDevice = thisDevice
    }

    public init(_ p: PhoneView, now: Date, timeZone: TimeZone = .current) {
        self.init(
            id: p.deviceId, name: p.name, line: PhonesRules.line(p, now: now, timeZone: timeZone), platform: p.platform, enabled: p.enabled,
            thisDevice: p.thisDevice
        )
    }

    var symbol: String { platform == "android" ? "smartphone" : "iphone" }
}

/// The code made to add a phone, as the sheet shows it.
public struct EnrollmentCodeUiState: Sendable, Equatable {
    public var code: String
    /// The `link://enroll` link the QR code holds.
    public var link: String
    /// "10.42.0.66", for typing on the new phone.
    public var server: String?
    /// When the code runs out, on this phone's clock.
    public var expiresAt: Date
    public var timeZone: TimeZone

    public init(code: String, link: String, server: String?, expiresAt: Date, timeZone: TimeZone = .current) {
        self.code = code
        self.link = link
        self.server = server
        self.expiresAt = expiresAt
        self.timeZone = timeZone
    }

    /// `expiresAt` from `PhonesModel.codeExpiresAt`; without it, Link's `expires_at` as it is.
    public init(_ c: EnrollmentCodeResponse, expiresAt: Date?, timeZone: TimeZone = .current) {
        self.init(
            code: c.code, link: c.enrollUri, server: PhonesRules.server(c.enrollUri),
            expiresAt: expiresAt ?? PhonesRules.codeExpiresAt(c.expiresAt, answeredAt: Date(), serverDate: nil), timeZone: timeZone
        )
    }

    /// "Works once, until 05:43 · 10 min left", or "This code has run out".
    public func expiry(at now: Date) -> String { PhonesRules.expiry(expiresAt, now: now, timeZone: timeZone) }

    public func ranOut(at now: Date) -> Bool { now >= expiresAt }
}

/// What Phones shows: shut until the check passed; then Link's list, the change on its way,
/// and why something failed.
public struct PhonesUiState: Sendable, Equatable {
    public var unlocked: Bool
    public var checking: Bool
    public var lockMessage: String?
    /// Nil before Link has answered.
    public var phones: [PhoneRow]?
    public var notFound: Bool
    public var loadError: String?
    /// The phone a change is on its way for.
    public var busy: String?
    public var error: String?
    /// Add a phone: the code, while it is made, and why it couldn't be.
    public var code: EnrollmentCodeUiState?
    public var makingCode: Bool
    public var codeError: String?
    /// This phone's server key (the enrolled pin), shown to compare with a new phone's.
    public var serverKey: String?
    /// Link's PIN for new phones.
    public var pin: PairingPinStatus
    /// The PIN sheet while it is open.
    public var pinChange: PinChangeState?

    public init(
        unlocked: Bool, checking: Bool = false, lockMessage: String? = nil, phones: [PhoneRow]? = nil, notFound: Bool = false,
        loadError: String? = nil, busy: String? = nil, error: String? = nil, code: EnrollmentCodeUiState? = nil, makingCode: Bool = false,
        codeError: String? = nil, serverKey: String? = nil, pin: PairingPinStatus = .unknown, pinChange: PinChangeState? = nil
    ) {
        self.unlocked = unlocked
        self.checking = checking
        self.lockMessage = lockMessage
        self.phones = phones
        self.notFound = notFound
        self.loadError = loadError
        self.busy = busy
        self.error = error
        self.code = code
        self.makingCode = makingCode
        self.codeError = codeError
        self.serverKey = serverKey
        self.pin = pin
        self.pinChange = pinChange
    }

    /// Add a phone's codes: hidden once a PIN is set (new phones join with it; Link refuses app codes then).
    var codesOffered: Bool { pin != .set }
    /// The PIN row shows once Link has said something about it (not for an older Link).
    var pinRowShown: Bool { pin != .unknown && pin != .older }
}

/// Which sheet Phones has open: a phone's, or Add a phone. When Phones locks (Link went to the
/// background) both close, so unlocking again doesn't bring one back; a phone's closes when
/// its row is gone (removed here or on another phone).
struct PhonesSheets: Equatable {
    /// The phone whose sheet is open.
    var selected: String?
    var adding = false

    /// The open sheet's phone, while Phones is open and lists it.
    func row(in state: PhonesUiState) -> PhoneRow? {
        guard state.unlocked, let selected else { return nil }
        return state.phones?.first { $0.id == selected }
    }

    /// Phones changed: drop a sheet that no longer belongs.
    mutating func follow(_ state: PhonesUiState) {
        guard state.unlocked else {
            selected = nil
            adding = false
            return
        }
        if selected != nil, row(in: state) == nil { selected = nil }
        // A PIN was set (here or on another phone): codes are no longer offered.
        if !state.codesOffered { adding = false }
    }
}

/// Settings › Phones: every phone on Link; a tap opens one (rename, disable or enable,
/// remove); Add a phone makes a code. Shut until the phone's own check passes, and again
/// once Link has been in the background.
public struct PhonesScreen: View {
    var state: PhonesUiState
    /// The code's sheet hides the code (the app switcher's picture, Control Centre).
    var hidden: Bool
    var onUnlock: () -> Void
    var onRename: (String, String) -> Void
    var onEnabled: (String, Bool) -> Void
    var onRemove: (String) -> Void
    var onMakeCode: (String) -> Void
    var onCloseCode: () -> Void
    var onDismissError: () -> Void
    var onPin: () -> Void
    var onPinDigit: (Character) -> Void
    var onPinDelete: () -> Void
    var onClosePin: () -> Void

    @State private var sheets: PhonesSheets

    public init(
        state: PhonesUiState, hidden: Bool = false, adding: Bool = false, onUnlock: @escaping () -> Void = {},
        onRename: @escaping (String, String) -> Void = { _, _ in }, onEnabled: @escaping (String, Bool) -> Void = { _, _ in },
        onRemove: @escaping (String) -> Void = { _ in }, onMakeCode: @escaping (String) -> Void = { _ in },
        onCloseCode: @escaping () -> Void = {}, onDismissError: @escaping () -> Void = {}, onPin: @escaping () -> Void = {},
        onPinDigit: @escaping (Character) -> Void = { _ in }, onPinDelete: @escaping () -> Void = {}, onClosePin: @escaping () -> Void = {}
    ) {
        self.state = state
        self.hidden = hidden
        self.onUnlock = onUnlock
        self.onRename = onRename
        self.onEnabled = onEnabled
        self.onRemove = onRemove
        self.onMakeCode = onMakeCode
        self.onCloseCode = onCloseCode
        self.onDismissError = onDismissError
        self.onPin = onPin
        self.onPinDigit = onPinDigit
        self.onPinDelete = onPinDelete
        self.onClosePin = onClosePin
        _sheets = State(initialValue: PhonesSheets(adding: adding))
    }

    public var body: some View {
        Group {
            if !state.unlocked {
                locked
            } else if state.notFound {
                ContentUnavailableView(
                    PhonesRules.newer, systemImage: "info.circle",
                    description: Text("Update the call service on the server to manage phones here.")
                )
            } else if let phones = state.phones {
                list(phones)
            } else if let error = state.loadError {
                ContentUnavailableView {
                    Label(error, systemImage: "exclamationmark.circle")
                } actions: {
                    Button("Try again", action: onUnlock)
                }
            } else {
                ProgressView("Loading phones…")
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(LinkColor.groupedBackground)
        .navigationTitle(PhonesText.title)
        .tint(LinkColor.primary)
        .sheet(item: Binding(get: { sheets.row(in: state) }, set: { if $0 == nil { sheets.selected = nil } })) { row in
            PhoneSheet(
                phone: row, busy: state.busy == row.id, error: state.error,
                onRename: { onRename(row.id, $0) }, onEnabled: { onEnabled(row.id, $0) },
                onRemove: { onRemove(row.id) }, onClose: { sheets.selected = nil; onDismissError() }
            )
        }
        .sheet(isPresented: Binding(get: { sheets.adding && state.unlocked }, set: { if !$0 { sheets.adding = false; onCloseCode() } })) {
            AddPhoneSheet(
                code: state.code, making: state.makingCode, error: state.codeError, hidden: hidden,
                onMake: onMakeCode, onClose: { sheets.adding = false; onCloseCode() }
            )
        }
        .sheet(isPresented: Binding(get: { state.unlocked && state.pinChange != nil }, set: { if !$0 { onClosePin() } })) {
            if let change = state.pinChange {
                PinChangeSheet(state: change, onDigit: onPinDigit, onDelete: onPinDelete, onClose: onClosePin)
            }
        }
        .onChange(of: state) { _, now in sheets.follow(now) }
    }

    private var locked: some View {
        ContentUnavailableView {
            Label("Phones are locked", systemImage: "lock.fill")
        } description: {
            Text(state.lockMessage ?? "Use Face ID or your passcode to manage the phones that use Link.")
        } actions: {
            Button(action: onUnlock) {
                BusyLabel(busy: state.checking, text: state.checking ? "Checking…" : "Unlock", symbol: "faceid")
            }
            .buttonStyle(.borderedProminent)
            .disabled(state.checking)
        }
    }

    private func list(_ phones: [PhoneRow]) -> some View {
        List {
            if let error = state.error, sheets.row(in: state) == nil {
                Section {
                    Banner(symbol: "exclamationmark.circle.fill", text: error)
                        .foregroundStyle(LinkColor.onErrorContainer)
                        .accessibilityLabel("Error: \(error)")
                }
                .listRowBackground(LinkColor.errorContainer)
            }
            if let error = state.loadError {
                Section {
                    Banner(symbol: "wifi.exclamationmark", text: error)
                        .foregroundStyle(LinkColor.onWarnContainer)
                }
                .listRowBackground(LinkColor.warnContainer)
            }
            Section {
                ForEach(phones) { phone in
                    Button { sheets.selected = phone.id } label: {
                        SettingsRow(symbol: phone.symbol, title: phone.name, subtitle: phone.line) {
                            if state.busy == phone.id {
                                ProgressView().accessibilityLabel("Saving")
                            } else if !phone.enabled {
                                Image(systemName: "pause.circle.fill")
                                    .foregroundStyle(LinkColor.warn)
                                    .accessibilityLabel("Disabled")
                            } else if phone.thisDevice {
                                Image(systemName: "checkmark.circle.fill")
                                    .foregroundStyle(LinkColor.ok)
                                    .accessibilityLabel("This phone")
                            }
                            Image(systemName: "chevron.right")
                                .font(.footnote.weight(.semibold))
                                .foregroundStyle(LinkColor.outline)
                                .accessibilityHidden(true)
                        }
                        .opacity(phone.enabled ? 1 : 0.6)
                    }
                    .buttonStyle(.plain)
                    .accessibilityHint("Opens \(phone.name)")
                }
            } footer: {
                Text(PhonesText.footnote)
            }
            .listRowBackground(LinkColor.groupedRow)
            joiningAtHome
            if state.codesOffered {
                Section {
                    Button { sheets.adding = true } label: {
                        Label("Add a phone", systemImage: "plus.circle.fill")
                    }
                }
                .listRowBackground(LinkColor.groupedRow)
            }
        }
        .listStyle(.insetGrouped)
        .linkGroupedList()
    }
}

extension PhonesScreen {
    /// Joining at home: the PIN for new phones (set or changed here) and this Link's server key,
    /// which a new phone shows before its PIN is entered.
    @ViewBuilder var joiningAtHome: some View {
        if state.pinRowShown || state.serverKey != nil {
            Section {
                if state.pinRowShown {
                    SettingsRow(symbol: "lock.fill", title: PairingText.pinRow, subtitle: PairingText.pinSubtitle(state.pin)) {
                        if state.pin == .set || state.pin == .notSet {
                            Button(state.pin == .set ? PairingText.changePin : PairingText.setPin, action: onPin)
                                .buttonStyle(.bordered)
                                .buttonBorderShape(.capsule)
                                .accessibilityLabel(state.pin == .set ? PairingText.changeTitle : PairingText.setTitle)
                        }
                    }
                }
                if let key = state.serverKey {
                    SettingsRow(symbol: "key.fill", title: PairingText.keyLabel, subtitle: HomeServer.fingerprint(key), monospaced: true) {
                        EmptyView()
                    }
                    .accessibilityLabel(PairingText.spokenKey(key))
                }
            } header: {
                Text(PairingText.phonesGroup)
            } footer: {
                Text(state.pin == .set ? PairingText.keyFooter + " " + PairingText.addWithPin : PairingText.keyFooter)
            }
            .listRowBackground(LinkColor.groupedRow)
        }
    }
}

/// One phone: its name to change, Disable or Enable, and Remove (after a confirm). The phone
/// in hand can only be renamed here.
public struct PhoneSheet: View {
    var phone: PhoneRow
    var busy: Bool
    var error: String?
    var onRename: (String) -> Void
    var onEnabled: (Bool) -> Void
    var onRemove: () -> Void
    var onClose: () -> Void

    @State private var name: String
    @State private var confirming: Bool

    public init(
        phone: PhoneRow, busy: Bool = false, error: String? = nil, confirming: Bool = false, onRename: @escaping (String) -> Void = { _ in },
        onEnabled: @escaping (Bool) -> Void = { _ in }, onRemove: @escaping () -> Void = {}, onClose: @escaping () -> Void = {}
    ) {
        self.phone = phone
        self.busy = busy
        self.error = error
        self.onRename = onRename
        self.onEnabled = onEnabled
        self.onRemove = onRemove
        self.onClose = onClose
        _name = State(initialValue: phone.name)
        _confirming = State(initialValue: confirming)
    }

    public var body: some View {
        DialogSheet(title: phone.name) {
            Text(phone.line)
            VStack(alignment: .leading, spacing: 6) {
                Text("Name")
                    .font(.footnote)
                    .accessibilityHidden(true)
                HStack(spacing: 8) {
                    TextField("Name", text: $name)
                        .textInputAutocapitalization(.words)
                        .autocorrectionDisabled()
                        .submitLabel(.done)
                        .onSubmit(save)
                        .foregroundStyle(LinkColor.onSurface)
                        .padding(.horizontal, 14)
                        .frame(minHeight: 48)
                        .background(LinkColor.surfaceContainerHighest, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                        .accessibilityLabel("Name")
                    Button("Save", action: save)
                        .buttonStyle(.bordered)
                        .buttonBorderShape(.capsule)
                        .disabled(busy || name.trimmingCharacters(in: .whitespaces) == phone.name)
                }
            }
            .disabled(busy)
            if phone.thisDevice {
                Text(PhonesText.thisPhoneNote)
                    .font(.subheadline)
            }
            if let error {
                Text(error)
                    .foregroundStyle(LinkColor.error)
                    .accessibilityLabel("Error: \(error)")
            }
        } actions: {
            if !phone.thisDevice {
                if confirming {
                    Text(PhonesText.removeText)
                        .font(.subheadline)
                        .foregroundStyle(LinkColor.onSurfaceVariant)
                        .frame(maxWidth: .infinity, alignment: .leading)
                    Button(role: .destructive, action: onRemove) {
                        BusyLabel(busy: busy, text: busy ? "Removing…" : "Remove \(phone.name)")
                    }
                    .buttonStyle(WideButtonStyle())
                    .tint(LinkColor.error)
                    .disabled(busy)
                    Button("Keep it") { confirming = false }
                        .buttonStyle(WideButtonStyle(prominent: false))
                        .disabled(busy)
                } else {
                    Button { onEnabled(!phone.enabled) } label: {
                        BusyLabel(busy: busy, text: phone.enabled ? "Disable" : "Enable", symbol: phone.enabled ? "pause.circle" : "play.circle")
                    }
                    .buttonStyle(WideButtonStyle(prominent: !phone.enabled))
                    .disabled(busy)
                    Button(role: .destructive) { confirming = true } label: {
                        Label("Remove", systemImage: "trash")
                    }
                    .buttonStyle(WideButtonStyle(prominent: false))
                    .tint(LinkColor.error)
                    .disabled(busy)
                }
            }
            Button("Close", action: onClose)
                .buttonStyle(WideButtonStyle(prominent: false))
        }
        .onChange(of: phone.name) { _, new in name = new }
    }

    private func save() {
        guard !busy else { return }
        onRename(name)
    }
}

/// Add a phone: its name, then the code to scan or type on it, once. The code is drawn from
/// memory only, and covered while Link isn't in front (the app switcher keeps a picture).
public struct AddPhoneSheet: View {
    var code: EnrollmentCodeUiState?
    var making: Bool
    var error: String?
    var hidden: Bool
    /// The clock the countdown reads; nil: the phone's, ticking every second.
    var now: Date?
    var onMake: (String) -> Void
    var onClose: () -> Void

    @State private var name = ""

    public init(
        code: EnrollmentCodeUiState? = nil, making: Bool = false, error: String? = nil, hidden: Bool = false, now: Date? = nil, name: String = "",
        onMake: @escaping (String) -> Void = { _ in }, onClose: @escaping () -> Void = {}
    ) {
        self.code = code
        self.making = making
        self.error = error
        self.hidden = hidden
        self.now = now
        self.onMake = onMake
        self.onClose = onClose
        _name = State(initialValue: name)
    }

    public var body: some View {
        if let code {
            if let now {
                codeView(code, now: now)
            } else {
                TimelineView(.periodic(from: .now, by: 1)) { context in codeView(code, now: context.date) }
            }
        } else {
            DialogSheet(title: "Add a phone") {
                Text(PhonesText.addIntro)
                VStack(alignment: .leading, spacing: 6) {
                    Text("Name of the new phone")
                        .font(.footnote)
                        .accessibilityHidden(true)
                    TextField("Work iPhone", text: $name)
                        .textInputAutocapitalization(.words)
                        .autocorrectionDisabled()
                        .submitLabel(.go)
                        .onSubmit { if canMake { onMake(name) } }
                        .foregroundStyle(LinkColor.onSurface)
                        .padding(.horizontal, 14)
                        .frame(minHeight: 48)
                        .background(LinkColor.surfaceContainerHighest, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                        .disabled(making)
                        .accessibilityLabel("Name of the new phone")
                }
                if let error {
                    Text(error)
                        .foregroundStyle(LinkColor.error)
                        .accessibilityLabel("Error: \(error)")
                }
            } actions: {
                Button { onMake(name) } label: {
                    BusyLabel(busy: making, text: making ? "Making a code…" : "Make a code", symbol: "qrcode")
                }
                .buttonStyle(WideButtonStyle())
                .disabled(!canMake)
                Button("Cancel", action: onClose)
                    .buttonStyle(WideButtonStyle(prominent: false))
            }
        }
    }

    private var canMake: Bool { !making && !name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }

    @ViewBuilder
    private func codeView(_ code: EnrollmentCodeUiState, now: Date) -> some View {
        if code.ranOut(at: now) {
            DialogSheet(title: "Scan on the new phone") {
                VStack(spacing: 10) {
                    Image(systemName: "timer").font(.largeTitle).accessibilityHidden(true)
                    Text(PhonesRules.codeRanOut).font(.headline)
                    Text(PhonesRules.codeRanOutText)
                }
                .frame(maxWidth: .infinity)
                .multilineTextAlignment(.center)
            } actions: {
                Button("Done", action: onClose)
                    .buttonStyle(WideButtonStyle())
            }
        } else {
            liveCode(code, now: now)
        }
    }

    private func liveCode(_ code: EnrollmentCodeUiState, now: Date) -> some View {
        DialogSheet(title: "Scan on the new phone") {
            ZStack {
                VStack(spacing: 14) {
                    QRCodeImage(text: code.link)
                        .frame(width: 220, height: 220)
                        .padding(12)
                        .background(Color.white, in: RoundedRectangle(cornerRadius: 16, style: .continuous))
                        .accessibilityLabel("QR code to add a phone")
                    Text(code.code)
                        .font(.title2.monospaced().weight(.semibold))
                        .foregroundStyle(LinkColor.onSurface)
                        .accessibilityLabel("Code \(code.code.map(String.init).joined(separator: " "))")
                    if let server = code.server {
                        Text("Server \(server)")
                            .font(.subheadline.monospaced())
                    }
                    Label(code.expiry(at: now), systemImage: "timer")
                        .font(.subheadline)
                }
                .frame(maxWidth: .infinity)
                .opacity(hidden ? 0 : 1)
                .accessibilityHidden(hidden)
                if hidden {
                    VStack(spacing: 10) {
                        Image(systemName: "eye.slash.fill").font(.largeTitle)
                        Text(PhonesText.hidden).font(.subheadline)
                    }
                    .foregroundStyle(LinkColor.onSurfaceVariant)
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                    .background(LinkColor.surfaceContainerLow)
                }
            }
            Text(PhonesText.scanHint)
        } actions: {
            Button("Done", action: onClose)
                .buttonStyle(WideButtonStyle())
        }
    }
}

/// A QR code, drawn sharp at any size.
struct QRCodeImage: View {
    var text: String

    var body: some View {
        if let image = Self.image(text) {
            Image(uiImage: image)
                .interpolation(.none)
                .resizable()
                .scaledToFit()
        } else {
            Image(systemName: "qrcode").resizable().scaledToFit()
        }
    }

    static func image(_ text: String) -> UIImage? {
        let filter = CIFilter.qrCodeGenerator()
        filter.message = Data(text.utf8)
        filter.correctionLevel = "M"
        guard let output = filter.outputImage, let cg = CIContext().createCGImage(output, from: output.extent) else { return nil }
        return UIImage(cgImage: cg)
    }
}
