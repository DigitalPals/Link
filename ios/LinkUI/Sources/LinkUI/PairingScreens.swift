import LinkKit
import SwiftUI

// Joining with a PIN on the home Wi-Fi (docs/call-service-api.md 3.2), with the same words as
// Android: Connect at home finds Link and asks for a key comparison before a PIN.
// The digits are typed on Link's own
// pad (no keyboard, so nothing is suggested, learned or autofilled) and shown only as dots.

// MARK: - The PIN pad

/// Six dots, filled as digits are entered.
struct PinDots: View {
    var count: Int

    var body: some View {
        HStack(spacing: 18) {
            ForEach(0..<PinEntry.length, id: \.self) { i in
                Circle()
                    .fill(i < count ? LinkColor.onSurface : Color.clear)
                    .overlay { Circle().strokeBorder(LinkColor.onSurface, lineWidth: 1.5) }
                    .frame(width: 14, height: 14)
            }
        }
        .padding(.vertical, 6)
        .accessibilityElement()
        .accessibilityLabel(PairingText.spokenCount(count))
        .privacySensitive()
        .animation(.snappy(duration: 0.15), value: count)
    }
}

/// The digits 0–9 and Delete, in round keys as the iPhone's passcode screen.
struct PinPad: View {
    var enabled = true
    var onDigit: (Character) -> Void
    var onDelete: () -> Void

    @State private var taps = 0
    private static let rows: [[Character?]] = [["1", "2", "3"], ["4", "5", "6"], ["7", "8", "9"], [nil, "0", "⌫"]]

    var body: some View {
        Grid(horizontalSpacing: 24, verticalSpacing: 14) {
            ForEach(Self.rows.indices, id: \.self) { r in
                GridRow {
                    ForEach(Self.rows[r].indices, id: \.self) { c in
                        key(Self.rows[r][c])
                    }
                }
            }
        }
        .disabled(!enabled)
        .opacity(enabled ? 1 : 0.45)
        .sensoryFeedback(.impact(weight: .light), trigger: taps)
        .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
    }

    @ViewBuilder
    private func key(_ k: Character?) -> some View {
        switch k {
        case nil:
            Color.clear.frame(width: 76, height: 76).accessibilityHidden(true)
        case "⌫":
            Button {
                taps += 1
                onDelete()
            } label: {
                Image(systemName: "delete.left")
                    .font(.title2)
                    .foregroundStyle(LinkColor.onSurface)
                    .frame(width: 76, height: 76)
                    .contentShape(Circle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Delete")
        case let d?:
            Button {
                taps += 1
                onDigit(d)
            } label: {
                Text(String(d))
                    .font(.system(size: 34, weight: .regular))
                    .foregroundStyle(LinkColor.onSurface)
                    .frame(width: 76, height: 76)
            }
            .buttonStyle(PinKeyStyle())
            .accessibilityLabel(String(d))
        }
    }
}

struct PinKeyStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .background(Circle().fill(configuration.isPressed ? LinkColor.surfaceContainerHighest : LinkColor.surfaceContainerHigh))
            .contentShape(Circle())
    }
}

// MARK: - Connect at home

/// What Connect at home's page shows.
public struct PairUiState: Sendable, Equatable {
    public enum Page: Sendable, Equatable { case searching, notFound, older, found, locked, create, confirm, enter }

    public var page: Page
    /// "10.42.0.66".
    public var host: String?
    /// The server key's pin (the full one; the page shows its first 12 characters).
    public var key: String?
    public var digits: Int
    public var sending: Bool
    public var error: String?

    public init(page: Page, host: String? = nil, key: String? = nil, digits: Int = 0, sending: Bool = false, error: String? = nil) {
        self.page = page
        self.host = host
        self.key = key
        self.digits = digits
        self.sending = sending
        self.error = error
    }

    @MainActor
    public init(_ p: PairingModel) {
        let page: Page = switch p.phase {
        case .idle, .searching: .searching
        case .notFound: .notFound
        case .older: .older
        case .found: p.server?.mode == .locked ? .locked : .found
        case .create: .create
        case .confirm: .confirm
        case .enter: .enter
        }
        self.init(
            page: page, host: p.server?.display, key: p.server?.pin, digits: p.digits, sending: p.sending,
            error: p.error
        )
    }

    var isPin: Bool { [.create, .confirm, .enter].contains(page) }
}

/// Connect at home: looking, what was found (with its key), and the PIN pages.
public struct PairScreen: View {
    @State private var address = ""
    var onManual: (String) -> Void
    var state: PairUiState
    var onSearch: () -> Void
    var onCheckAgain: () -> Void
    var onConnect: () -> Void
    var onKeyDiffers: () -> Void
    var onUseCode: () -> Void
    var onDigit: (Character) -> Void
    var onDelete: () -> Void

    public init(
        state: PairUiState, onSearch: @escaping () -> Void = {}, onManual: @escaping (String) -> Void = { _ in },
        onCheckAgain: @escaping () -> Void = {},
        onConnect: @escaping () -> Void = {}, onKeyDiffers: @escaping () -> Void = {},
        onUseCode: @escaping () -> Void = {}, onDigit: @escaping (Character) -> Void = { _ in }, onDelete: @escaping () -> Void = {}
    ) {
        self.state = state
        self.onSearch = onSearch
        self.onCheckAgain = onCheckAgain
        self.onManual = onManual
        self.onConnect = onConnect
        self.onKeyDiffers = onKeyDiffers
        self.onUseCode = onUseCode
        self.onDigit = onDigit
        self.onDelete = onDelete
    }

    public var body: some View {
        FoldAware {
            ScrollFill(maxWidth: 480) {
                if state.isPin { pin } else { finding }
            }
            .padding(.horizontal, 24)
        }
        .background(LinkColor.groupedBackground.ignoresSafeArea())
        .tint(LinkColor.primary)
        .navigationTitle(PairingText.connectAtHome)
        .navigationBarTitleDisplayMode(.inline)
        .navigationBarBackButtonHidden(state.sending)
    }

    // MARK: Finding

    @ViewBuilder private var finding: some View {
        Spacer(minLength: 24).frame(maxHeight: 64)
        switch state.page {
        case .searching:
            ProgressView().controlSize(.large).padding(.bottom, 20)
            title(PairingText.searching)
            paragraph(PairingText.searchingHint)
            Spacer(minLength: 24)
            Button(PairingText.useCode, action: onUseCode)
                .buttonStyle(WideButtonStyle(prominent: false))
                .padding(.bottom, 16)
        case .notFound:
            BigAvatar(symbol: "wifi.exclamationmark", container: LinkColor.surfaceContainerHigh, content: LinkColor.onSurfaceVariant, size: 96)
                .padding(.bottom, 20)
            title(state.error == PairingText.homeOnly ? "Can’t pair on this network" : PairingText.notFound)
            if let error = state.error {
                errorCard(error).padding(.top, 14)
            } else {
                paragraph(PairingText.notFoundBody)
            }
            manualAddress
            Spacer(minLength: 24)
            buttons(primary: (PairingText.searchAgain, onSearch), secondary: (PairingText.useCode, onUseCode))
        case .older:
            BigAvatar(symbol: "arrow.up.circle", container: LinkColor.warnContainer, content: LinkColor.onWarnContainer, size: 96)
                .padding(.bottom, 20)
            title(PairingText.olderTitle)
            paragraph(PairingText.olderBody)
            manualAddress
            Spacer(minLength: 24)
            buttons(primary: (PairingText.useCode, onUseCode), secondary: (PairingText.searchAgain, onSearch))
        case .locked:
            BigAvatar(symbol: "lock.fill", container: LinkColor.primaryContainer, content: LinkColor.onPrimaryContainer, size: 96)
                .padding(.bottom, 20)
            title(PairingText.lockedTitle)
            paragraph(PairingText.lockedBody)
            keyCard.padding(.top, 20)
            if let error = state.error { errorCard(error).padding(.top, 12) }
            Spacer(minLength: 24)
            Button(PairingText.keyDifferent, action: onKeyDiffers).padding(.bottom, 12)
            buttons(primary: (PairingText.checkAgain, onCheckAgain), secondary: (PairingText.useCode, onUseCode))
        default:
            found
        }
    }

    private var manualAddress: some View {
        VStack(spacing: 10) {
            TextField(PairingText.address, text: $address)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .keyboardType(.numbersAndPunctuation)
                .submitLabel(.go)
                .onSubmit { onManual(address) }
                .padding(16)
                .background(LinkColor.surfaceContainerHigh, in: RoundedRectangle(cornerRadius: 14))
            Button(PairingText.lookUp) { onManual(address) }
                .buttonStyle(WideButtonStyle(prominent: false))
                .disabled(address.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
        }
        .padding(.top, 18)
    }

    @ViewBuilder private var found: some View {
        BigAvatar(
            symbol: "exclamationmark.shield.fill",
            container: LinkColor.warnContainer, content: LinkColor.onWarnContainer, size: 96
        )
        .padding(.bottom, 20)
        title(PairingText.foundUnknown)
        paragraph(PairingText.foundUnknownBody)
        keyCard.padding(.top, 20)
        if let error = state.error { errorCard(error).padding(.top, 12) }
        Spacer(minLength: 24)
        buttons(primary: (PairingText.keyMatches, onConnect), secondary: (PairingText.keyDifferent, onKeyDiffers))
        Button(PairingText.useCode, action: onUseCode).padding(.bottom, 16)
    }

    /// The server's address and key, in large monospaced groups to compare.
    private var keyCard: some View {
        ToneCard(tone: .high) {
            if let host = state.host {
                Text("Link at \(host)")
                    .font(.footnote)
                    .foregroundStyle(LinkColor.onSurfaceVariant)
            }
            Text(PairingText.keyLabel)
                .font(.subheadline.weight(.semibold))
                .foregroundStyle(LinkColor.onSurface)
                .padding(.top, 6)
            if let key = state.key {
                Text(HomeServer.fingerprint(key))
                    .font(.title.monospaced().weight(.medium))
                    .foregroundStyle(LinkColor.onSurface)
                    .minimumScaleFactor(0.6)
                    .lineLimit(1)
                    .textSelection(.enabled)
                    .padding(.top, 4)
                    .accessibilityLabel(PairingText.spokenKey(key))
            }
        }
    }

    // MARK: The PIN

    @ViewBuilder private var pin: some View {
        if let host = state.host, let key = state.key {
            Label {
                Text("\(host) · \(HomeServer.fingerprint(key))").font(.footnote.monospaced())
            } icon: {
                Image(systemName: "lock.fill").font(.caption)
            }
            .foregroundStyle(LinkColor.onSurfaceVariant)
            .padding(.horizontal, 12)
            .padding(.vertical, 6)
            .background(LinkColor.surfaceContainerHigh, in: Capsule())
            .padding(.top, 16)
            .accessibilityElement(children: .ignore)
            .accessibilityLabel("Link at \(host), \(PairingText.spokenKey(key))")
        }
        Spacer(minLength: 16).frame(maxHeight: 40)
        title(pinTitle)
        paragraph(pinBody)
        PinDots(count: state.digits).padding(.top, 22)
        Group {
            if state.sending {
                HStack(spacing: 8) {
                    ProgressView()
                    Text("Joining Link…")
                }
                .foregroundStyle(LinkColor.onSurfaceVariant)
            } else if let error = state.error {
                Text(error).foregroundStyle(LinkColor.error).accessibilityLabel("Error: \(error)")
            } else {
                Text(" ").accessibilityHidden(true)
            }
        }
        .font(.subheadline)
        .multilineTextAlignment(.center)
        .frame(minHeight: 40)
        .padding(.top, 8)
        Spacer(minLength: 16)
        PinPad(enabled: !state.sending, onDigit: onDigit, onDelete: onDelete)
            .padding(.bottom, 24)
    }

    private var pinTitle: String {
        switch state.page {
        case .create: PairingText.createTitle
        case .confirm: PairingText.confirmTitle
        default: PairingText.enterTitle
        }
    }

    private var pinBody: String {
        switch state.page {
        case .create: PairingText.createBody
        case .confirm: PairingText.confirmBody
        default: PairingText.enterBody
        }
    }

    // MARK: Parts

    private func title(_ text: String) -> some View {
        Text(text)
            .font(.title2.weight(.semibold))
            .foregroundStyle(LinkColor.onSurface)
            .multilineTextAlignment(.center)
            .accessibilityAddTraits(.isHeader)
    }

    private func paragraph(_ text: String) -> some View {
        Text(text)
            .font(.subheadline)
            .foregroundStyle(LinkColor.onSurfaceVariant)
            .multilineTextAlignment(.center)
            .fixedSize(horizontal: false, vertical: true)
            .padding(.top, 8)
    }

    private func errorCard(_ text: String) -> some View {
        ToneCard(tone: .error, padding: 12) { Banner(symbol: "exclamationmark.circle", text: text) }
    }

    private func buttons(primary: (String, () -> Void), secondary: (String, () -> Void)) -> some View {
        VStack(spacing: 10) {
            Button(primary.0, action: primary.1).buttonStyle(WideButtonStyle())
            Button(secondary.0, action: secondary.1).buttonStyle(WideButtonStyle(prominent: false))
        }
        .padding(.bottom, 16)
    }
}

// MARK: - Settings › Phones › PIN

/// Set a PIN, or change it: the current PIN first, then the new one twice, on Link's pad.
public struct PinChangeSheet: View {
    var state: PinChangeState
    var onDigit: (Character) -> Void
    var onDelete: () -> Void
    var onClose: () -> Void

    public init(state: PinChangeState, onDigit: @escaping (Character) -> Void = { _ in }, onDelete: @escaping () -> Void = {}, onClose: @escaping () -> Void = {}) {
        self.state = state
        self.onDigit = onDigit
        self.onDelete = onDelete
        self.onClose = onClose
    }

    public var body: some View {
        NavigationStack {
            ScrollFill(maxWidth: 480) {
                if state.step == .done {
                    Spacer(minLength: 24)
                    BigAvatar(symbol: "checkmark", container: LinkColor.primaryContainer, content: LinkColor.onPrimaryContainer, size: 96)
                    Text(PairingText.pinSaved)
                        .font(.title3.weight(.semibold))
                        .foregroundStyle(LinkColor.onSurface)
                        .multilineTextAlignment(.center)
                        .padding(.top, 20)
                    Spacer(minLength: 24)
                    Button("Done", action: onClose)
                        .buttonStyle(WideButtonStyle())
                        .padding(.bottom, 16)
                } else {
                    Text(stepTitle)
                        .font(.title2.weight(.semibold))
                        .foregroundStyle(LinkColor.onSurface)
                        .padding(.top, 12)
                        .accessibilityAddTraits(.isHeader)
                    Text(stepBody)
                        .font(.subheadline)
                        .foregroundStyle(LinkColor.onSurfaceVariant)
                        .multilineTextAlignment(.center)
                        .fixedSize(horizontal: false, vertical: true)
                        .padding(.top, 8)
                    PinDots(count: state.digits).padding(.top, 22)
                    Group {
                        if state.busy {
                            HStack(spacing: 8) {
                                ProgressView()
                                Text("Saving…")
                            }
                            .foregroundStyle(LinkColor.onSurfaceVariant)
                        } else if let error = state.error {
                            Text(error).foregroundStyle(LinkColor.error).accessibilityLabel("Error: \(error)")
                        } else {
                            Text(" ").accessibilityHidden(true)
                        }
                    }
                    .font(.subheadline)
                    .multilineTextAlignment(.center)
                    .frame(minHeight: 40)
                    .padding(.top, 8)
                    Spacer(minLength: 16)
                    PinPad(enabled: !state.busy, onDigit: onDigit, onDelete: onDelete)
                        .padding(.bottom, 24)
                }
            }
            .padding(.horizontal, 24)
            .background(LinkColor.groupedBackground.ignoresSafeArea())
            .navigationTitle(state.changing ? PairingText.changeTitle : PairingText.setTitle)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                if state.step != .done {
                    ToolbarItem(placement: .cancellationAction) {
                        Button("Cancel", action: onClose).disabled(state.busy)
                    }
                }
            }
        }
        .tint(LinkColor.primary)
        .interactiveDismissDisabled(state.busy)
    }

    private var stepTitle: String {
        switch state.step {
        case .current: PairingText.currentTitle
        case .new: PairingText.newTitle
        case .again, .done: PairingText.againTitle
        }
    }

    private var stepBody: String {
        switch state.step {
        case .current: PairingText.currentBody
        case .new: PairingText.newBody
        case .again, .done: PairingText.againBody
        }
    }
}
