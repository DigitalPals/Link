import LinkKit
import SwiftUI
import UIKit

public struct KeypadState: Sendable, Equatable {
    /// What was typed or pasted: digits, `+`, `*`, `#`.
    public var input: String
    public var status: LineStatus
    /// The refusal from the last press of the call button, until the number changes.
    public var refusal: String?
    /// "Later" on the permissions step: remind until the permissions are in place.
    public var permissionsMissing: Bool
    /// The contact with the typed number, if any.
    public var contact: ContactMatch?
    /// From two digits: up to three people or numbers whose number has them.
    public var suggestions: [ContactResult]
    /// The typed number is a favourite (the Favourite chip is filled).
    public var favourite: Bool
    /// Starring needs the Link server.
    public var favouritesEditable: Bool
    /// Quiet hours apply now: their chip beside the line's.
    public var quietHours: Bool
    /// The next call's Transcribe switch (contract 4.14): on or off; nil hides it (Link has no
    /// transcripts).
    public var transcribe: Bool?

    public init(
        input: String = "", status: LineStatus = .ready, refusal: String? = nil, permissionsMissing: Bool = false,
        contact: ContactMatch? = nil, suggestions: [ContactResult] = [], favourite: Bool = false, favouritesEditable: Bool = true,
        quietHours: Bool = false, transcribe: Bool? = nil
    ) {
        self.input = input
        self.status = status
        self.refusal = refusal
        self.permissionsMissing = permissionsMissing
        self.contact = contact
        self.suggestions = suggestions
        self.favourite = favourite
        self.favouritesEditable = favouritesEditable
        self.quietHours = quietHours
        self.transcribe = transcribe
    }

    /// A whole number Link may call: Message, Add contact and Favourite under it.
    public var complete: Bool {
        if case .allowed = NumberRules.normalizeOutbound(input) { return true }
        return false
    }
}

public enum KeypadText {
    /// The longest number the keypad holds.
    public static let maxInput = 32

    /// Shown under a number the pilot allows: "Landline · calls out on your mobile number",
    /// "Sanne Visser · Mobile" for a contact, "Voicemail · calls out on your mobile number"
    /// for 1233 (as on Android).
    public static func kindLine(_ input: String, contact: ContactMatch? = nil) -> String? {
        if input.isEmpty { return nil }
        let check = NumberRules.normalizeOutbound(input)
        if check == .allowed(e164: NumberRules.voicemail) { return "Voicemail · calls out on your mobile number" }
        if let contact, case .allowed = check {
            return [contact.name, contact.label ?? PhoneFormat.kindLabel(input)].compactMap { $0 }.joined(separator: " · ")
        }
        if let kind = PhoneFormat.kindLabel(input) { return "\(kind) · calls out on your mobile number" }
        if case .allowed = check { return "Calls out on your mobile number" }
        return nil
    }

    /// A number from a recent or the clipboard, as the keypad holds it: national digits.
    public static func input(_ raw: String) -> String {
        let kept = raw.filter { $0.isASCII && ($0.isNumber || $0 == "+" || $0 == "*" || $0 == "#") }
        return String(PhoneFormat.toNational(String(kept)).prefix(maxInput))
    }

    public static let paused = "This phone is paused on the server and won't ring."
    public static let pinMismatchTitle = "Server key changed."
    public static let pinMismatchText = "Open Settings to check the connection, or sign out and enroll again."
    public static let voicemailHint = "Hold 1 for voicemail"

    /// How many suggestions fit above the number: none below two digits, at most three, and
    /// only as many as leave the keys their smallest height.
    public static func suggestionsShown(_ count: Int, height: CGFloat, reserved: CGFloat) -> Int {
        let room = height - reserved - 4 * (minKeyHeight + 8)
        return max(0, min(count, maxSuggestions, Int(room / suggestionHeight)))
    }

    static let maxSuggestions = 3
    static let suggestionHeight: CGFloat = 52
    static let minKeyHeight: CGFloat = 48

    /// Paste found no number in what was copied.
    public static let noNumberToPaste = "No number to paste."
}

/// How the keypad fits its window. The keys follow the height left over, so the status
/// chip, the number, the keys, the call row and the tab bar are all on screen: upright, one
/// column whose keys shrink (suggestions go first); on a short, wide window (a phone on its
/// side, a compact height) the number on the left and the keys with the call row on the right.
public struct KeypadLayout: Equatable, Sendable {
    public var sideBySide: Bool
    public var keyHeight: CGFloat
    /// Between the rows of keys.
    public var spacing: CGFloat
    /// How many suggestions are shown.
    public var suggestions: Int

    public static let maxKeyHeight: CGFloat = 74
    /// Keys never get shorter than this; below it the window is too short for one column.
    public static let minKeyHeight: CGFloat = 32
    /// The call row below the keys in the side-by-side layout: the button and its gaps.
    static let sideCallRow: CGFloat = 72 + 6 + 8

    /// `reserved`: the one column's height without keys and suggestions (chip, cards,
    /// number, its line or card, chips, call row).
    public static func make(size: CGSize, compactHeight: Bool, reserved: CGFloat, suggestions count: Int) -> KeypadLayout {
        let h = size.height
        let side = size.width > size.height && (compactHeight || h < 480)
        if side {
            let spacing: CGFloat = 6
            let room = h - sideCallRow - spacing - 3 * spacing - 8
            let key = min(maxKeyHeight, max(minKeyHeight, (room / 4).rounded(.down)))
            // The left column has the one column's room above the keys, less the call row.
            let left = reserved - 90
            let shown = max(0, min(count, KeypadText.maxSuggestions, Int((h - left) / KeypadText.suggestionHeight)))
            return KeypadLayout(sideBySide: true, keyHeight: key, spacing: spacing, suggestions: shown)
        }
        let spacing: CGFloat = h < 620 ? 8 : 12
        let shown = KeypadText.suggestionsShown(count, height: h, reserved: reserved)
        let room = h - reserved - CGFloat(shown) * KeypadText.suggestionHeight
        let key = min(maxKeyHeight, max(minKeyHeight, (room / 4 - spacing).rounded(.down)))
        return KeypadLayout(sideBySide: false, keyHeight: key, spacing: spacing, suggestions: shown)
    }

    /// The height the one column takes (side by side: the keys' column).
    public func height(reserved: CGFloat) -> CGFloat {
        let keys = 4 * keyHeight + 3 * spacing
        if sideBySide { return keys + Self.sideCallRow + spacing }
        return reserved + CGFloat(suggestions) * KeypadText.suggestionHeight + keys + spacing
    }
}

/// A long press shows iOS's edit menu with Paste, as the Phone app's number field does.
/// The system's own Paste reads the clipboard without iOS asking “Allow paste?”.
struct PasteMenuArea: UIViewRepresentable {
    var onPaste: (String?) -> Void

    func makeUIView(context: Context) -> PasteMenuView {
        let view = PasteMenuView()
        view.onPaste = onPaste
        return view
    }

    func updateUIView(_ view: PasteMenuView, context: Context) {
        view.onPaste = onPaste
    }
}

final class PasteMenuView: UIView, UIEditMenuInteractionDelegate {
    var onPaste: ((String?) -> Void)?
    private var menu: UIEditMenuInteraction?

    override init(frame: CGRect) {
        super.init(frame: frame)
        backgroundColor = .clear
        isAccessibilityElement = false
        let menu = UIEditMenuInteraction(delegate: self)
        addInteraction(menu)
        self.menu = menu
        addGestureRecognizer(UILongPressGestureRecognizer(target: self, action: #selector(pressed(_:))))
    }

    required init?(coder: NSCoder) { nil }

    override var canBecomeFirstResponder: Bool { true }

    override func canPerformAction(_ action: Selector, withSender sender: Any?) -> Bool {
        action == #selector(paste(_:))
    }

    override func paste(_ sender: Any?) {
        onPaste?(UIPasteboard.general.string)
    }

    @objc private func pressed(_ gesture: UILongPressGestureRecognizer) {
        guard gesture.state == .began else { return }
        becomeFirstResponder()
        menu?.presentEditMenu(with: UIEditMenuConfiguration(identifier: nil, sourcePoint: gesture.location(in: self)))
    }
}

/// The keypad: the line's status chip, suggestions while typing, the number as typed with
/// the live number check (and Message, Add contact and Favourite under a whole number), and
/// the keys, which get shorter to make room.
public struct KeypadScreen: View {
    var state: KeypadState
    var onKey: (Character) -> Void
    var onBackspace: () -> Void
    var onClear: () -> Void
    var onCall: () -> Void
    var onUsePhoneApp: () -> Void
    /// Paste from the number's menu, with what the clipboard holds (nil: nothing).
    var onPaste: (String?) -> Void
    var onFixPermissions: () -> Void
    var onContacts: () -> Void
    var onVoicemail: () -> Void
    var onSuggestion: (ContactResult) -> Void
    var onCallSuggestion: (ContactResult) -> Void
    var onMessage: () -> Void
    var onAddContact: () -> Void
    var onFavourite: () -> Void
    var onStatus: () -> Void
    /// The Quiet hours chip: opens Quiet hours.
    var onQuietHours: () -> Void
    /// The Transcribe chip: the next call's choice.
    var onTranscribe: (Bool) -> Void

    @ScaledMetric(relativeTo: .largeTitle) private var numberSize: CGFloat = 40
    /// The line chip's row (taller with large text, or with the chips one under the other):
    /// the keys give way for what it takes beyond one chip's 34 pt.
    @State private var chipRowHeight: CGFloat = 34
    @Environment(\.verticalSizeClass) private var verticalSizeClass

    public init(
        state: KeypadState,
        onKey: @escaping (Character) -> Void = { _ in },
        onBackspace: @escaping () -> Void = {},
        onClear: @escaping () -> Void = {},
        onCall: @escaping () -> Void = {},
        onUsePhoneApp: @escaping () -> Void = {},
        onPaste: @escaping (String?) -> Void = { _ in },
        onFixPermissions: @escaping () -> Void = {},
        onContacts: @escaping () -> Void = {},
        onVoicemail: @escaping () -> Void = {},
        onSuggestion: @escaping (ContactResult) -> Void = { _ in },
        onCallSuggestion: @escaping (ContactResult) -> Void = { _ in },
        onMessage: @escaping () -> Void = {},
        onAddContact: @escaping () -> Void = {},
        onFavourite: @escaping () -> Void = {},
        onStatus: @escaping () -> Void = {},
        onQuietHours: @escaping () -> Void = {},
        onTranscribe: @escaping (Bool) -> Void = { _ in }
    ) {
        self.state = state
        self.onKey = onKey
        self.onBackspace = onBackspace
        self.onClear = onClear
        self.onCall = onCall
        self.onUsePhoneApp = onUsePhoneApp
        self.onPaste = onPaste
        self.onFixPermissions = onFixPermissions
        self.onContacts = onContacts
        self.onVoicemail = onVoicemail
        self.onSuggestion = onSuggestion
        self.onCallSuggestion = onCallSuggestion
        self.onMessage = onMessage
        self.onAddContact = onAddContact
        self.onFavourite = onFavourite
        self.onStatus = onStatus
        self.onQuietHours = onQuietHours
        self.onTranscribe = onTranscribe
    }

    public var body: some View {
        let live = NumberRules.liveRefusal(state.input)
        let formatted = PhoneFormat.format(state.input)
        let banners = (state.status == .paused ? 1 : 0) + (state.status == .pinMismatch ? 1 : 0) + (state.permissionsMissing ? 1 : 0)
        let chips = live == nil && state.refusal == nil && state.complete
        GeometryReader { geo in
            // The keys give way first: room for the chip, the number, its card and the call row.
            let reserved: CGFloat = 258 + CGFloat(banners) * 64 + (live != nil || state.refusal != nil ? 60 : 0) + (chips ? 44 : 0)
                + max(0, (chipRowHeight - 34).rounded())
            let layout = KeypadLayout.make(
                size: geo.size, compactHeight: verticalSizeClass == .compact, reserved: reserved, suggestions: state.suggestions.count
            )
            let shown = Array(state.suggestions.prefix(layout.suggestions))
            if layout.sideBySide {
                // A phone on its side: the number on the left, the keys and the call row on the right.
                HStack(spacing: 16) {
                    ScrollFill {
                        upper(shown, live: live, formatted: formatted, chips: chips, side: true)
                    }
                    .frame(maxWidth: .infinity)
                    VStack(spacing: 0) {
                        Spacer(minLength: 0)
                        pad(layout, width: (geo.size.width - 16) / 2)
                        callRow(layout, live: live, formatted: formatted)
                    }
                    .frame(maxWidth: 380)
                }
                .padding(.horizontal, 8)
                .frame(width: geo.size.width, height: geo.size.height)
            } else {
                VStack(spacing: 0) {
                    upper(shown, live: live, formatted: formatted, chips: chips)
                    pad(layout, width: geo.size.width)
                    callRow(layout, live: live, formatted: formatted)
                }
                .frame(width: geo.size.width, height: geo.size.height)
            }
        }
        // White (black in dark mode) under grey keys, as the iPhone's own keypad.
        .tint(LinkColor.primary)
        .background(LinkColor.surfaceContainerLowest.ignoresSafeArea())
    }

    /// The line's chip, quiet hours' while they apply, and Transcribe while Link has transcripts.
    @ViewBuilder
    private var lineChips: some View {
        // A button only when there's something to open: a disabled one would grey "ready" out.
        if state.status.banner == nil {
            StatusChip(status: state.status)
                .probe("status")
        } else {
            Button(action: onStatus) {
                StatusChip(status: state.status)
                    .probe("status")
            }
            .buttonStyle(.plain)
            .accessibilityHint("Opens Settings")
        }
        if state.quietHours {
            Button(action: onQuietHours) {
                QuietHoursChip()
                    .probe("quiet hours")
            }
            .buttonStyle(.plain)
            .accessibilityHint("Opens Quiet hours")
        }
        if let on = state.transcribe {
            TranscribeChip(state: on ? .on : .off, action: onTranscribe)
        }
    }

    /// Everything above the keys: the status chip (and quiet hours' while they apply), the
    /// line's cards, suggestions, the number (a long press there pastes) with its kind,
    /// refusal or chips.
    @ViewBuilder
    private func upper(_ shown: [ContactResult], live: NumberRefusal?, formatted: String, chips: Bool, side: Bool = false) -> some View {
        VStack(spacing: 0) {
            // Side by side, or one under the other when they don't fit (a long line status
            // with large text), so neither is squeezed or cut off.
            ViewThatFits(in: .horizontal) {
                HStack(spacing: 8) { lineChips }
                VStack(spacing: 8) { lineChips }
            }
            .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { chipRowHeight = $0 }
            .padding(.top, 12)
            if state.status == .paused {
                ToneCard(tone: .warn, padding: 12) {
                    Banner(symbol: "pause.circle.fill", text: KeypadText.paused)
                }
                .frame(maxWidth: 440)
                .padding(.top, 12)
            }
            if state.status == .pinMismatch {
                ToneCard(tone: .error, padding: 12) {
                    Banner(symbol: "exclamationmark.shield.fill", title: KeypadText.pinMismatchTitle, text: KeypadText.pinMismatchText)
                }
                .frame(maxWidth: 440)
                .padding(.top, 12)
            }
            if state.permissionsMissing {
                // Orange: the keypad is white, and this needs a look.
                ToneCard(tone: .warn, padding: 12) {
                    HStack(spacing: 8) {
                        Banner(symbol: "bell.slash.fill", text: "Link can't work properly until it has the permissions it needs.")
                        Spacer(minLength: 0)
                        Button("Allow", action: onFixPermissions)
                            .buttonStyle(.borderless)
                            .font(.subheadline.weight(.semibold))
                    }
                }
                .frame(maxWidth: 440)
                .padding(.top, 12)
            }
            if !shown.isEmpty {
                suggestions(shown)
                    .padding(.top, 10)
            }
            // The number's area, from the cards down: a long press offers Paste, as in the
            // Phone app, also while nothing is typed.
            VStack(spacing: 0) {
                Spacer(minLength: 8)
                if state.input.isEmpty && DialingProfile.current.hasVoicemailShortcut {
                    Label(KeypadText.voicemailHint, systemImage: "recordingtape")
                        .font(.subheadline)
                        .foregroundStyle(LinkColor.onSurfaceVariant)
                        .frame(maxWidth: .infinity, minHeight: 48)
                        .accessibilityLabel("No number typed")
                        .accessibilityAction(named: "Paste a number") { onPaste(UIPasteboard.general.string) }
                } else {
                    numberDisplay(formatted)
                }
            }
            .overlay { PasteMenuArea(onPaste: onPaste) }
            if let live {
                refusalCard(live, formatted: formatted)
            } else if let refusal = state.refusal {
                ToneCard(tone: .error, padding: 12) {
                    Banner(symbol: "nosign", title: refusal)
                }
                .frame(maxWidth: 440)
                .padding(.top, 12)
            } else {
                Text(KeypadText.kindLine(state.input, contact: state.contact) ?? " ")
                    .font(.subheadline)
                    .foregroundStyle(LinkColor.onSurfaceVariant)
                    .multilineTextAlignment(.center)
                    .padding(.top, 4)
                if chips {
                    chipRow.padding(.top, 10)
                }
            }
            Spacer(minLength: 8)
        }
        .padding(.horizontal, side ? 8 : 24)
    }

    private func pad(_ layout: KeypadLayout, width: CGFloat) -> some View {
        let keyWidth = min(92, max(56, (min(width, 440) - 48) / 3 - 10))
        return DialPad(
            keyWidth: keyWidth, keyHeight: layout.keyHeight, spacing: layout.spacing, onVoicemail: holdOne,
            voicemailReady: state.input.isEmpty, onKey: onKey
        )
        .frame(maxWidth: 380)
        .padding(.horizontal, layout.sideBySide ? 0 : 24)
    }

    private func callRow(_ layout: KeypadLayout, live: NumberRefusal?, formatted: String) -> some View {
        HStack {
            contactsButton
            Spacer()
            DialButton(
                enabled: !state.input.isEmpty && live == nil, label: formatted.isEmpty ? "Call" : "Call \(formatted)",
                size: layout.keyHeight >= 60 ? 72 : 64, action: onCall
            )
            .probe("call")
            Spacer()
            backspace
        }
        .frame(maxWidth: 340)
        .padding(.top, layout.spacing + 6)
        .padding(.bottom, layout.sideBySide ? 8 : 14)
    }

    /// The people and numbers with the digits typed, in an inset group; a tap fills the
    /// number, the phone button calls.
    private func suggestions(_ rows: [ContactResult]) -> some View {
        VStack(spacing: 0) {
            ForEach(Array(rows.enumerated()), id: \.element.id) { i, result in
                if i > 0 { Divider().padding(.leading, 60) }
                HStack(spacing: 12) {
                    Button { onSuggestion(result) } label: {
                        HStack(spacing: 12) {
                            PersonAvatar(name: result.name, contactId: result.contactId, size: 34)
                            VStack(alignment: .leading, spacing: 1) {
                                MatchText(text: result.title, query: result.name == nil ? state.input : "", isNumber: true)
                                    .font(.subheadline.weight(.medium))
                                    .foregroundStyle(LinkColor.onSurface)
                                    .lineLimit(1)
                                if let subtitle = result.subtitle {
                                    MatchText(text: subtitle, query: result.name == nil ? "" : state.input, isNumber: true)
                                        .font(.footnote)
                                        .foregroundStyle(LinkColor.onSurfaceVariant)
                                        .lineLimit(1)
                                }
                            }
                            Spacer(minLength: 0)
                        }
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    RoundIconButton(symbol: "phone.fill", label: "Call \(result.title)") { onCallSuggestion(result) }
                }
                .padding(.horizontal, 12)
                .frame(height: KeypadText.suggestionHeight)
            }
        }
        .background(LinkColor.surfaceContainerLow, in: RoundedRectangle(cornerRadius: 16, style: .continuous))
        .frame(maxWidth: 440)
    }

    /// Under a whole number Link may call; the words alone when the symbols don't fit.
    private var chipRow: some View {
        ViewThatFits(in: .horizontal) {
            chips.labelStyle(.titleAndIcon)
            chips.labelStyle(.titleOnly)
        }
    }

    private var chips: some View {
        HStack(spacing: 8) {
            Button("Message", systemImage: "message", action: onMessage)
            if state.contact == nil {
                Button("Add contact", systemImage: "person.crop.circle.badge.plus", action: onAddContact)
            }
            Button("Favourite", systemImage: state.favourite ? "star.fill" : "star", action: onFavourite)
                .disabled(!state.favouritesEditable)
                .accessibilityLabel(state.favourite ? "Remove from favourites" : "Add to favourites")
        }
        .buttonStyle(.bordered)
        .buttonBorderShape(.capsule)
        .controlSize(.small)
        .font(.footnote.weight(.medium))
        .lineLimit(1)
    }

    /// Holding 1, like the system dialers and Link on Android: voicemail on an empty keypad,
    /// a 1 while a number is being typed. The voicemail mark on 1 stays either way.
    func holdOne() {
        if state.input.isEmpty { onVoicemail() } else { onKey("1") }
    }

    private func numberDisplay(_ formatted: String) -> some View {
        Text(formatted.isEmpty ? " " : formatted)
            .font(.system(size: numberSize))
            .foregroundStyle(LinkColor.onSurface)
            .lineLimit(1)
            .minimumScaleFactor(0.5)
            .frame(maxWidth: .infinity, minHeight: 48)
            .accessibilityLabel(formatted.isEmpty ? "No number typed" : formatted)
            .accessibilityAction(named: "Paste a number") { onPaste(UIPasteboard.general.string) }
    }

    private func refusalCard(_ refusal: NumberRefusal, formatted: String) -> some View {
        ToneCard(tone: .error, padding: 12) {
            if refusal == .emergency {
                Banner(
                    symbol: "nosign",
                    title: refusal.message,
                    text: "Use the phone's own dialer for \(formatted); it calls over the mobile network directly."
                )
                HStack {
                    Spacer()
                    Button("Use phone app", action: onUsePhoneApp)
                        .buttonStyle(.borderedProminent)
                        .buttonBorderShape(.capsule)
                        .tint(LinkColor.onErrorContainer)
                        .foregroundStyle(LinkColor.errorContainer)
                }
                .padding(.top, 8)
            } else {
                Banner(symbol: "nosign", title: refusal.message)
            }
        }
        .frame(maxWidth: 440)
        .padding(.top, 12)
    }

    /// The system's contact picker (no permission needed): the picked number goes on the keypad.
    private var contactsButton: some View {
        Button(action: onContacts) {
            Image(systemName: "person.crop.circle.fill")
                .font(.title2)
                .foregroundStyle(LinkColor.primary)
                .frame(width: 56, height: 56)
                .contentShape(Circle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel("Contacts")
        .accessibilityHint("Picks a number from your contacts")
    }

    @ViewBuilder private var backspace: some View {
        if state.input.isEmpty {
            Color.clear.frame(width: 56, height: 56)
        } else {
            Image(systemName: "delete.left")
                .font(.title2)
                .foregroundStyle(LinkColor.onSurfaceVariant)
                .frame(width: 56, height: 56)
                .contentShape(Circle())
                .onTapGesture(perform: onBackspace)
                .onLongPressGesture(minimumDuration: 0.5, perform: onClear)
                .accessibilityElement()
                .accessibilityLabel("Delete")
                .accessibilityAddTraits(.isButton)
                .accessibilityAction { onBackspace() }
                .accessibilityAction(named: "Clear the number", onClear)
        }
    }
}
