import LinkKit
import SwiftUI

/// The call screens' look, as the Android app's design B has it (docs/design/android-design-b,
/// `screens/CALLS.md`): the caller's colour fills the screen, deep at the bottom and the same in
/// light and dark mode, with white text and round frosted-glass buttons on it, white while on.
/// Red hangs up; green only ever answers (Answer, Pick up).
enum CallStyle {
    /// A number that isn't a contact: Link blue into indigo.
    static let numberColours: (top: Color, bottom: Color) = (Color(rgb: 0x6F9BFF), Color(rgb: 0x4F46E5))

    /// The caller's colours: a contact's avatar gradient (by name, the same everywhere), else blue.
    static func colours(contactName: String?) -> (top: Color, bottom: Color) {
        guard let name = contactName, !name.isEmpty else { return numberColours }
        return LinkColor.avatars[Avatar.tint(name) % LinkColor.avatars.count]
    }

    /// The contact's name for a call, only when its number matched a contact.
    static func contactName(_ call: CallUi) -> String? {
        call.number != nil ? call.contact?.name : nil
    }

    /// Text on the backdrop.
    static let text = Color.white
    static let secondaryText = Color.white.opacity(0.72)
    /// A control that's on: a white circle with a dark glyph.
    static let onFill = Color.white
    static let onGlyph = Color(rgb: 0x16171B)
    /// A control that can't be used now.
    static let offFill = Color.white.opacity(0.12)
    /// The glass of the round buttons and chips: a little white, so it reads on the dark end too.
    static var glass: Glass { Glass.regular.tint(Color.white.opacity(0.1)) }
}

extension EnvironmentValues {
    /// Set by the call screens: what is drawn sits on the caller's dark backdrop (the Transcribe
    /// switch turns to frosted glass there, and stays as it is on the keypad).
    @Entry var callBackdrop: Bool = false
}

/// The caller's colour behind a call screen: the avatar's gradient dimmed until white text
/// reads on it, a glow of each colour near the top, near black at the bottom.
struct CallBackdrop: View {
    var colours: (top: Color, bottom: Color)

    var body: some View {
        GeometryReader { geo in
            let reach = max(geo.size.width, geo.size.height)
            ZStack {
                LinearGradient(
                    stops: [
                        .init(color: Self.dim(colours.top, 0.55), location: 0),
                        .init(color: Self.dim(colours.bottom, 0.66), location: 0.4),
                        .init(color: Self.dim(colours.bottom, 0.88), location: 0.76),
                        .init(color: Self.dim(colours.bottom, 0.94), location: 1),
                    ],
                    startPoint: .top, endPoint: .bottom
                )
                RadialGradient(
                    colors: [Self.dim(colours.top, 0.47).opacity(0.7), .clear],
                    center: UnitPoint(x: 0.12, y: 0.03), startRadius: 0, endRadius: reach * 0.55
                )
                RadialGradient(
                    colors: [Self.dim(colours.bottom, 0.45).opacity(0.4), .clear],
                    center: UnitPoint(x: 1, y: 0.36), startRadius: 0, endRadius: reach * 0.42
                )
            }
        }
        .ignoresSafeArea()
        .accessibilityHidden(true)
    }

    /// The colour mixed with black: 0 keeps it, 1 is black.
    static func dim(_ colour: Color, _ amount: Double) -> Color {
        colour.mix(with: .black, by: amount, in: .device)
    }
}

extension View {
    /// The caller's backdrop behind a call screen, and white text on it in light mode too.
    func callBackdrop(_ colours: (top: Color, bottom: Color)) -> some View {
        self
            .background(CallBackdrop(colours: colours))
            .environment(\.colorScheme, .dark)
            .environment(\.callBackdrop, true)
    }

    /// Frosted glass in `shape`, or a white fill while `on`.
    @ViewBuilder func callGlass<S: Shape>(on: Bool = false, interactive: Bool = false, in shape: S) -> some View {
        if on {
            background(CallStyle.onFill, in: shape)
        } else {
            glassEffect(interactive ? CallStyle.glass.interactive() : CallStyle.glass, in: shape)
        }
    }
}

/// A round control on the backdrop: the symbol in a glass circle, white with a dark glyph while on.
struct CallControlCircle: View {
    var symbol: String
    var on = false
    var interactive = true
    var size: CGFloat = 72

    var body: some View {
        Image(systemName: symbol)
            .font(.system(size: size * 0.34, weight: .medium))
            .foregroundStyle(on ? CallStyle.onGlyph : CallStyle.text)
            .frame(width: size, height: size)
            .callGlass(on: on, interactive: interactive, in: Circle())
            .contentShape(Circle())
    }
}

/// A round control's label, under its circle.
struct CallControlLabel: View {
    var text: String

    var body: some View {
        Text(text)
            .font(.footnote.weight(.medium))
            .foregroundStyle(CallStyle.text)
            .multilineTextAlignment(.center)
            .lineLimit(2)
    }
}

/// A round control's face: the circle with its label under it, faded while it can't be used.
struct CallControlFace: View {
    var label: String
    var symbol: String
    var on = false
    var enabled = true

    var body: some View {
        VStack(spacing: 8) {
            CallControlCircle(symbol: symbol, on: on, interactive: enabled)
            CallControlLabel(text: label)
        }
        .opacity(enabled ? 1 : 0.4)
        .frame(maxWidth: .infinity)
    }
}

/// Who is calling: the contact's photo, else their initials on their gradient; a person in a
/// glass circle for a number.
struct CallFace: View {
    var contactName: String?
    var contactId: String?
    var size: CGFloat

    var body: some View {
        Group {
            if let contactName {
                PersonAvatar(name: contactName, contactId: contactId, size: size)
            } else {
                PhotoAvatar(contactId: contactId, size: size) {
                    BigAvatar(symbol: "person.fill", container: .clear, content: CallStyle.text, size: size, glass: true)
                }
            }
        }
        .accessibilityHidden(true)
    }
}

/// The in-call tone pad's keys: round frosted glass, as the iPhone's own. A tap sends the key's
/// tone; in a call there's no long press (no "+", no voicemail), as on the flat `DialPad` before.
struct TonePad: View {
    var keyHeight: CGFloat
    var spacing: CGFloat
    var onKey: (Character) -> Void

    @State private var taps = 0

    var body: some View {
        // Round: never taller than a key fits, never wider than its column.
        let side = min(keyHeight, 78)
        Grid(horizontalSpacing: 0, verticalSpacing: spacing) {
            ForEach(0..<4, id: \.self) { row in
                GridRow {
                    ForEach(0..<3, id: \.self) { col in
                        let (digit, letters) = DialPad.keys[row * 3 + col]
                        ToneKey(digit: digit, letters: digit == "0" ? "" : letters, side: side) {
                            taps += 1
                            onKey(digit)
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

private struct ToneKey: View {
    var digit: Character
    var letters: String
    var side: CGFloat
    var action: () -> Void

    var body: some View {
        // Small keys (a phone on its side) get smaller letters, so they stay inside the circle.
        let small = side < 60
        Button(action: action) {
            VStack(spacing: 0) {
                Text(String(digit))
                    .font(.system(size: min(34, side * 0.45), weight: .regular))
                    .foregroundStyle(CallStyle.text)
                Text(letters.isEmpty ? " " : letters)
                    .font(.system(size: small ? 8 : 10, weight: .semibold))
                    .tracking(small ? 1 : 1.5)
                    .foregroundStyle(CallStyle.secondaryText)
            }
            .frame(width: side, height: side)
            .contentShape(Circle())
        }
        .buttonStyle(.plain)
        .glassEffect(CallStyle.glass.interactive(), in: Circle())
        .accessibilityLabel(String(digit))
    }
}
