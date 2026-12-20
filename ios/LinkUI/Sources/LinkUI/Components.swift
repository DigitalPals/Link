import LinkKit
import SwiftUI

// MARK: - Cards and banners

enum CardTone { case high, outline, error, warn, ok }

/// The Android mockups' card: rounded 16 pt, tinted by its tone.
struct ToneCard<Content: View>: View {
    var tone: CardTone
    var padding: CGFloat = 16
    @ViewBuilder var content: Content

    var body: some View {
        let shape = RoundedRectangle(cornerRadius: 16, style: .continuous)
        VStack(alignment: .leading, spacing: 0) { content }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(padding)
            .foregroundStyle(foreground)
            .background(background, in: shape)
            .overlay {
                if tone == .outline { shape.strokeBorder(LinkColor.outlineVariant, lineWidth: 1) }
            }
    }

    private var background: Color {
        switch tone {
        // White on the grey page (dark grey on black), as iPhone Settings' groups.
        case .high: LinkColor.groupedRow
        case .outline: .clear
        case .error: LinkColor.errorContainer
        case .warn: LinkColor.warnContainer
        case .ok: LinkColor.okContainer
        }
    }

    private var foreground: Color {
        switch tone {
        case .high: LinkColor.onSurface
        case .outline: LinkColor.onSurfaceVariant
        case .error: LinkColor.onErrorContainer
        case .warn: LinkColor.onWarnContainer
        case .ok: LinkColor.onOkContainer
        }
    }
}

/// An icon and a message (a bold first line, then plain text) inside a ToneCard.
struct Banner: View {
    var symbol: String
    var title: String?
    var text: String?

    var body: some View {
        HStack(alignment: .firstTextBaseline, spacing: 12) {
            Image(systemName: symbol)
                .imageScale(.medium)
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 2) {
                if let title { Text(title).font(.subheadline.weight(.semibold)) }
                if let text { Text(text).font(.subheadline) }
            }
            .fixedSize(horizontal: false, vertical: true)
        }
        .accessibilityElement(children: .combine)
    }
}

/// Grey monospaced box for commands and codes; the text can be selected and copied.
struct CodeBox: View {
    var text: String

    var body: some View {
        Text(text)
            .font(.footnote.monospaced())
            .foregroundStyle(LinkColor.onSurface)
            .textSelection(.enabled)
            // A command wraps rather than losing its end.
            .fixedSize(horizontal: false, vertical: true)
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.horizontal, 12)
            .padding(.vertical, 10)
            .background(LinkColor.surfaceContainerHigh, in: RoundedRectangle(cornerRadius: 10, style: .continuous))
    }
}

// MARK: - Marks and avatars

/// The Link mark: the app icon (Interlock, docs/design/icon) as a rounded square, drawn
/// from the icon's vector glyph on its 512-unit grid so it stays sharp at any size.
struct LinkMark: View {
    var size: CGFloat = 40
    var corner: CGFloat = 12

    var body: some View {
        RoundedRectangle(cornerRadius: corner, style: .continuous)
            .fill(Interlock.background)
            .frame(width: size, height: size)
            .overlay {
                ZStack {
                    InterlockBubble(data: Interlock.greenBubble).fill(Interlock.green)
                    InterlockBubble(data: Interlock.whiteBubble).fill(Interlock.white)
                }
            }
            .accessibilityHidden(true)
    }
}

/// The Interlock icon's colours and outlines (docs/design/icon/link-glyph.svg).
enum Interlock {
    static let background = Color(red: 0x0D / 255, green: 0x0F / 255, blue: 0x13 / 255)
    static let green = Color(red: 0x34 / 255, green: 0xDA / 255, blue: 0x4F / 255)
    static let white = Color(red: 0xF4 / 255, green: 0xF5 / 255, blue: 0xF7 / 255)
    static let greenBubble = "M341 184L352 184Q387.62 184 412.81 209.19Q438 234.38 438 270L438 418Q438 426.28 432.14 432.14Q426.28 438 418 438L270 438Q234.38 438 209.19 412.81Q184 387.62 184 352L184 270Q184 236.41 206.76 211.72Q229.52 187.02 263 184.29L263 236.73Q251.2 239.21 243.6 248.58Q236 257.94 236 270L236 352Q236 366.08 245.96 376.04Q255.92 386 270 386L386 386L386 270Q386 255.92 376.04 245.96Q366.08 236 352 236L341 236Z"
    static let whiteBubble = "M171 328L94 328Q85.72 328 79.86 322.14Q74 316.28 74 308L74 160Q74 124.38 99.19 99.19Q124.38 74 160 74L242 74Q277.62 74 302.81 99.19Q328 124.38 328 160L328 242Q328 275.59 305.24 300.28Q282.48 324.98 249 327.71L249 275.27Q260.8 272.79 268.4 263.42Q276 254.06 276 242L276 160Q276 145.92 266.04 135.96Q256.08 126 242 126L160 126Q145.92 126 135.96 135.96Q126 145.92 126 160L126 276L171 276Z"
}

/// One bubble of the glyph: an SVG path of absolute M, L, Q and Z on a 512-unit square,
/// scaled to the shape's frame.
struct InterlockBubble: Shape {
    var data: String

    func path(in rect: CGRect) -> Path {
        let scale = min(rect.width, rect.height) / 512
        let point = { (x: Double, y: Double) in
            CGPoint(x: rect.minX + x * scale, y: rect.minY + y * scale)
        }
        var path = Path()
        var command: Character = "M"
        var numbers: [Double] = []
        func flush() {
            switch command {
            case "M" where numbers.count >= 2: path.move(to: point(numbers[0], numbers[1]))
            case "L" where numbers.count >= 2: path.addLine(to: point(numbers[0], numbers[1]))
            case "Q" where numbers.count >= 4:
                path.addQuadCurve(to: point(numbers[2], numbers[3]), control: point(numbers[0], numbers[1]))
            default: break
            }
            numbers = []
        }
        var token = ""
        for ch in data + " " {
            if ch.isLetter {
                if !token.isEmpty { numbers.append(Double(token) ?? 0); token = "" }
                flush()
                command = ch
                if ch == "Z" { path.closeSubpath() }
            } else if ch == " " || ch == "," {
                if !token.isEmpty { numbers.append(Double(token) ?? 0); token = "" }
            } else {
                token.append(ch)
            }
        }
        flush()
        return path
    }
}

/// The 112 pt round avatar of the call screens and the notices: the symbol on `container`, or,
/// on a call's backdrop (`glass`), in a frosted glass circle.
struct BigAvatar: View {
    var symbol: String
    var container: Color
    var content: Color
    var size: CGFloat = 112
    var glass = false

    var body: some View {
        Image(systemName: symbol)
            .font(.system(size: size * 0.42, weight: .regular))
            .foregroundStyle(content)
            .frame(width: size, height: size)
            .background { if !glass { Circle().fill(container) } }
            .glassEffect(glass ? CallStyle.glass : .identity, in: Circle())
            .accessibilityHidden(true)
    }
}

/// The keypad's status chip: a coloured dot and the line's state.
struct StatusChip: View {
    var status: LineStatus

    var body: some View {
        HStack(spacing: 8) {
            Circle().fill(led).frame(width: 8, height: 8)
            Text(status.label)
                .font(.subheadline.weight(.medium))
                .foregroundStyle(LinkColor.onSurface)
        }
        .padding(.leading, 12)
        .padding(.trailing, 14)
        .frame(minHeight: 34)
        .background(LinkColor.surfaceContainerHigh, in: Capsule())
        .accessibilityElement(children: .combine)
        .accessibilityLabel("Line: \(status.label)")
    }

    private var led: Color {
        switch status {
        case .ready: LinkColor.ok
        case .offline: LinkColor.outline
        case .pushNotSetUp: LinkColor.onWarnContainer
        case .paused, .pinMismatch: LinkColor.error
        case .checking: LinkColor.outlineVariant
        }
    }
}

/// A green or red check after a Settings row.
struct CheckMark: View {
    var ok: Bool?

    var body: some View {
        switch ok {
        case true?:
            Image(systemName: "checkmark.circle.fill")
                .foregroundStyle(LinkColor.ok)
                .accessibilityLabel("OK")
        case false?:
            Image(systemName: "exclamationmark.circle.fill")
                .foregroundStyle(LinkColor.error)
                .accessibilityLabel("Problem")
        case nil:
            EmptyView()
        }
    }
}

/// A spinner before a label while something runs.
struct BusyLabel: View {
    var busy: Bool
    var text: String
    var symbol: String?

    var body: some View {
        HStack(spacing: 8) {
            if busy {
                ProgressView().tint(.secondary)
            } else if let symbol {
                Image(systemName: symbol)
            }
            Text(text)
        }
    }
}

// MARK: - Keypad

/// The 3 × 4 keypad: round keys (up to 74 pt across) in columns up to 92 pt wide, as the
/// iPhone's own keypad. `flat` drops the key backgrounds, as on the in-call tone pad. A long press on 0 types "+" where "+" is allowed (`allowPlus`; not on
/// the tone pad by default); on the keypad (not the tone pad) a long press on 1 runs
/// `onVoicemail` (which calls Odido's voicemail on an empty keypad).
struct DialPad: View {
    /// What a long press on a key does.
    enum LongPress: Equatable {
        case type(Character)
        case voicemail
    }

    static func longPress(_ digit: Character, voicemail: Bool, plus: Bool = true) -> LongPress? {
        switch digit {
        case "0" where plus: .type("+")
        case "1" where voicemail && DialingProfile.current.hasVoicemailShortcut: .voicemail
        default: nil
        }
    }

    static let keys: [(Character, String)] = [
        ("1", ""), ("2", "ABC"), ("3", "DEF"),
        ("4", "GHI"), ("5", "JKL"), ("6", "MNO"),
        ("7", "PQRS"), ("8", "TUV"), ("9", "WXYZ"),
        ("*", ""), ("0", "+"), ("#", ""),
    ]

    var keyWidth: CGFloat = 92
    var keyHeight: CGFloat = 74
    var spacing: CGFloat = 12
    var flat = false
    /// Long press on 0 types "+"; nil: on the keypad, not on the (flat) tone pad.
    var allowPlus: Bool? = nil
    /// Long press on 1; nil on the tone pad.
    var onVoicemail: (() -> Void)? = nil
    /// VoiceOver offers "Call voicemail" on 1 (the keypad is empty).
    var voicemailReady = true
    var onKey: (Character) -> Void

    @State private var taps = 0

    var body: some View {
        let plusEnabled = allowPlus ?? !flat
        Grid(horizontalSpacing: 0, verticalSpacing: spacing) {
            ForEach(0..<4, id: \.self) { row in
                GridRow {
                    ForEach(0..<3, id: \.self) { col in
                        let (digit, rawLetters) = Self.keys[row * 3 + col]
                        let letters = (digit == "0" && !plusEnabled) ? "" : rawLetters
                        KeyButton(
                            digit: digit, letters: letters, width: keyWidth, height: keyHeight, flat: flat,
                            longPress: Self.longPress(digit, voicemail: onVoicemail != nil, plus: plusEnabled),
                            voicemailReady: voicemailReady,
                            onVoicemail: { onVoicemail?() }
                        ) { ch in
                            taps += 1
                            onKey(ch)
                        }
                        .frame(maxWidth: .infinity)
                    }
                }
            }
        }
        .sensoryFeedback(.impact(weight: .light), trigger: taps)
        .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
    }
}

/// Swallows the tap that ends a long press, and only that one. A long press on 1 can bring
/// the call screen over the keypad before the finger lifts; the key then never sees its
/// tap, so the next press starts afresh instead of losing its tap.
struct LongPressLatch: Equatable {
    private(set) var latched = false

    /// A finger went down on the key.
    mutating func pressBegan() { latched = false }

    /// The long press fired: the tap its release makes isn't a key press.
    mutating func longPressed() { latched = true }

    /// The key's tap: true when it types the key.
    mutating func tapped() -> Bool {
        defer { latched = false }
        return !latched
    }
}

private struct KeyButton: View {
    var digit: Character
    var letters: String
    var width: CGFloat
    var height: CGFloat
    var flat: Bool
    var longPress: DialPad.LongPress?
    var voicemailReady: Bool
    var onVoicemail: () -> Void
    var onKey: (Character) -> Void

    @State private var latch = LongPressLatch()

    var body: some View {
        // Round: as wide as the key is high, never wider than its column.
        let side = min(width, height)
        Button {
            if latch.tapped() { onKey(digit) }
        } label: {
            VStack(spacing: 0) {
                Text(String(digit))
                    .font(.system(size: min(34, side * 0.45), weight: .regular))
                    .foregroundStyle(LinkColor.onSurface)
                if longPress == .voicemail {
                    Image(systemName: "recordingtape")
                        .font(.system(size: 11, weight: .semibold))
                        .foregroundStyle(LinkColor.onSurfaceVariant)
                        .frame(height: 13)
                } else {
                    Text(letters.isEmpty ? " " : letters)
                        .font(.system(size: 11, weight: .semibold))
                        .tracking(1.5)
                        .foregroundStyle(LinkColor.onSurfaceVariant)
                }
            }
            .frame(width: side, height: side)
            .contentShape(Circle())
        }
        .buttonStyle(KeyStyle(flat: flat))
        .simultaneousGesture(
            LongPressGesture(minimumDuration: 0.5)
                .onChanged { _ in latch.pressBegan() }
                .onEnded { _ in
                    guard let longPress else { return }
                    latch.longPressed()
                    run(longPress)
                },
            including: longPress != nil ? .all : .subviews
        )
        .onDisappear { latch = LongPressLatch() }
        .accessibilityLabel(String(digit))
        .accessibilityActions {
            switch longPress {
            case .type(let c)?: Button("Type \(c)") { onKey(c) }
            case .voicemail?:
                if voicemailReady { Button("Call voicemail", action: onVoicemail) }
            case nil: EmptyView()
            }
        }
    }

    private func run(_ action: DialPad.LongPress) {
        switch action {
        case .type(let c): onKey(c)
        case .voicemail: onVoicemail()
        }
    }
}

private struct KeyStyle: ButtonStyle {
    var flat: Bool

    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .background(
                Circle().fill(configuration.isPressed ? LinkColor.surfaceContainerHighest : (flat ? Color.clear : LinkColor.surfaceContainerHigh))
            )
    }
}

/// The keypad's call button: a blue circle, as green only ever means answering. Faded
/// while there's nothing to call.
struct DialButton: View {
    var enabled = true
    var label: String
    var size: CGFloat = 72
    var action: () -> Void

    var body: some View {
        Button(action: action) {
            Image(systemName: "phone.fill")
                .font(.system(size: size * 0.4, weight: .regular))
                .foregroundStyle(LinkColor.onCall)
                .frame(width: size, height: size)
                .background(Circle().fill(LinkColor.dial.opacity(enabled ? 1 : 0.35)))
                .contentShape(Circle())
        }
        .buttonStyle(.plain)
        .disabled(!enabled)
        .accessibilityLabel(label)
    }
}

/// The call screens' red hang-up button: a round 72 pt button (smaller where room is short),
/// alone under the other buttons, with "End" under it when `caption` says so. Faded once the
/// call is over.
struct CallPill: View {
    var hangUp = false
    var enabled = true
    var label: String
    var caption: String? = nil
    var size: CGFloat = 72
    var action: () -> Void

    var body: some View {
        Button(action: action) {
            VStack(spacing: 8) {
                Image(systemName: hangUp ? "phone.down.fill" : "phone.fill")
                    .font(.system(size: size * 0.4, weight: .regular))
                    .foregroundStyle(enabled ? LinkColor.onCall : CallStyle.text.opacity(0.4))
                    .frame(width: size, height: size)
                    .background(Circle().fill(enabled ? (hangUp ? LinkColor.callRed : LinkColor.callGreen) : CallStyle.offFill))
                    .contentShape(Circle())
                if let caption {
                    Text(caption)
                        .font(.footnote.weight(.medium))
                        .foregroundStyle(CallStyle.text.opacity(enabled ? 1 : 0.5))
                }
            }
        }
        .buttonStyle(.plain)
        .disabled(!enabled)
        .accessibilityLabel(label)
        .accessibilityInputLabels([label] + (caption.map { [$0] } ?? []))
    }
}

/// Answer, Decline and Pick up: a 76 pt circle in its colour (green only ever answers) with a
/// white label under it, on a call's backdrop.
struct RoundCallButton: View {
    var label: String
    var symbol: String
    var color: Color
    var enabled = true
    var size: CGFloat = 76
    var action: () -> Void

    var body: some View {
        Button(action: action) {
            VStack(spacing: 10) {
                Image(systemName: symbol)
                    .font(.system(size: size * 0.4))
                    .foregroundStyle(enabled ? LinkColor.onCall : CallStyle.text.opacity(0.4))
                    .frame(width: size, height: size)
                    .background(Circle().fill(enabled ? color : CallStyle.offFill))
                    .contentShape(Circle())
                Text(label)
                    .font(.subheadline.weight(.medium))
                    .foregroundStyle(CallStyle.text.opacity(enabled ? 1 : 0.5))
            }
        }
        .buttonStyle(.plain)
        .disabled(!enabled)
        .accessibilityLabel(label)
    }
}

// MARK: - Layout helpers

/// A column that fills the screen and scrolls when its content (large text sizes) is taller;
/// a `Spacer` inside still pushes the buttons to the bottom when there is room.
struct ScrollFill<Content: View>: View {
    var maxWidth: CGFloat = .infinity
    var alignment: HorizontalAlignment = .center
    @ViewBuilder var content: Content

    var body: some View {
        GeometryReader { geo in
            ScrollView {
                VStack(alignment: alignment, spacing: 0) { content }
                    .frame(maxWidth: maxWidth)
                    .frame(maxWidth: .infinity)
                    .frame(minHeight: geo.size.height)
            }
            .scrollBounceBehavior(.basedOnSize)
        }
    }
}

/// Buttons side by side at equal widths. Its ideal width gives every label its own ideal
/// width, so inside ViewThatFits it's chosen only when no label has to wrap.
struct EqualWidthRow: Layout {
    var spacing: CGFloat = 10

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        guard !subviews.isEmpty else { return .zero }
        let gaps = spacing * CGFloat(subviews.count - 1)
        let width: CGFloat
        if let proposed = proposal.width, proposed.isFinite {
            width = proposed
        } else {
            let widest = subviews.map { $0.sizeThatFits(.unspecified).width }.max() ?? 0
            width = widest * CGFloat(subviews.count) + gaps
        }
        let each = max(0, (width - gaps) / CGFloat(subviews.count))
        let height = subviews.map { $0.sizeThatFits(ProposedViewSize(width: each, height: nil)).height }.max() ?? 0
        return CGSize(width: width, height: height)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        guard !subviews.isEmpty else { return }
        let gaps = spacing * CGFloat(subviews.count - 1)
        let each = max(0, (bounds.width - gaps) / CGFloat(subviews.count))
        var x = bounds.minX
        for subview in subviews {
            subview.place(at: CGPoint(x: x, y: bounds.midY), anchor: .leading, proposal: ProposedViewSize(width: each, height: bounds.height))
            x += each + spacing
        }
    }
}

/// A full-width prominent button, as the bottom of the enrollment screens has.
struct WideButtonStyle: PrimitiveButtonStyle {
    var prominent = true

    func makeBody(configuration: Configuration) -> some View {
        Group {
            if prominent {
                Button(role: configuration.role, action: configuration.trigger) { configuration.label.frame(maxWidth: .infinity) }
                    .buttonStyle(.borderedProminent)
            } else {
                Button(role: configuration.role, action: configuration.trigger) { configuration.label.frame(maxWidth: .infinity) }
                    .buttonStyle(.bordered)
            }
        }
        .controlSize(.large)
        .buttonBorderShape(.capsule)
    }
}
