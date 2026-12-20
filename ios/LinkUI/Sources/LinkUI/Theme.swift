import SwiftUI
import UIKit

/// Link's colours: the iPhone's own system colours, as the Android app's design B copies them
/// (docs/design/android-design-b, Android's `theme/Theme.kt`). Blue is the one accent; green only
/// ever means answering a call; red is for problems and hanging up; orange for "needs a look";
/// purple for the assistant and quiet hours. The token names are the old Material ones, so the
/// screens read the same.
public enum LinkColor {
    /// The accent: buttons, links, switches, selections, "ready".
    public static let primary = Color(uiColor: .systemBlue)
    public static let onPrimary = Color.white
    public static let primaryContainer = Color(light: 0xE5F0FF, dark: 0x0B2D52)
    public static let onPrimaryContainer = Color(light: 0x00346E, dark: 0xCFE4FF)

    /// The page: light grey, black in dark mode, as iPhone Settings.
    public static let surface = Color(uiColor: .systemGroupedBackground)
    public static let onSurface = Color(uiColor: .label)
    public static let onSurfaceVariant = Color(uiColor: .secondaryLabel)
    /// Chevrons, faint glyphs and the offline dot.
    public static let outline = Color(uiColor: .systemGray)
    /// Hairlines.
    public static let outlineVariant = Color(uiColor: .opaqueSeparator)
    public static let surfaceContainerLowest = Color(uiColor: .systemBackground)
    /// Groups and cards: white on the grey page, dark grey on black.
    public static let surfaceContainerLow = Color(uiColor: .secondarySystemGroupedBackground)
    /// Fills: the keypad's keys, chips, quiet buttons.
    public static let surfaceContainerHigh = Color(light: 0xE5E5EA, dark: 0x2C2C2E)
    /// A pressed key, a placeholder.
    public static let surfaceContainerHighest = Color(light: 0xD1D1D6, dark: 0x3A3A3C)
    public static let inverseSurface = Color(light: 0x1C1C1E, dark: 0xF2F2F7)
    public static let inverseOnSurface = Color(light: 0xFFFFFF, dark: 0x1C1C1E)

    public static let error = Color(uiColor: .systemRed)
    public static let onError = Color.white
    public static let errorContainer = Color(light: 0xFFE5E3, dark: 0x3B1411)
    public static let onErrorContainer = Color(light: 0x9B1C14, dark: 0xFFB4AB)

    /// "All good" is blue, not green: green means answering a call.
    public static let ok = Color(uiColor: .systemBlue)
    public static let okContainer = Color(light: 0xE5F0FF, dark: 0x0B2D52)
    public static let onOkContainer = Color(light: 0x00346E, dark: 0xCFE4FF)
    public static let warnContainer = Color(light: 0xFFF1DC, dark: 0x3D2A0A)
    public static let onWarnContainer = Color(light: 0x8A4A00, dark: 0xFFC777)
    /// Orange for "needs a look" dots and words.
    public static let warn = Color(uiColor: .systemOrange)
    /// The assistant and quiet hours: purple.
    public static let quietContainer = Color(light: 0xF3E8FC, dark: 0x35204A)
    public static let onQuietContainer = Color(light: 0x5B1F7A, dark: 0xE6CCFF)

    /// Answer green and hang-up red, as CallKit's own buttons.
    public static let callGreen = Color(uiColor: .systemGreen)
    public static let callRed = Color(uiColor: .systemRed)
    public static let onCall = Color.white
    /// Placing a call (the keypad's call button): blue, as green means answering.
    public static let dial = Color(uiColor: .systemBlue)

    /// WhatsApp's lane (design B): teal, apart from the blue of texts. Its sent bubbles, its
    /// tag and route line, and the fill behind a picked WhatsApp row unfolded.
    public static let wa = Color(light: 0x12A1B7, dark: 0x38C2D8)
    /// Teal words on the page (the route line, "Read", a group's sender).
    public static let waText = Color(light: 0x087F92, dark: 0x5CD3E8)
    public static let waBubble = Color(light: 0x0B8FA4, dark: 0x0E7E91)
    public static let waContainer = Color(light: 0xDDF3F6, dark: 0x0B3A42)
    /// The lanes' switch (WhatsApp | Texts): the track, and the picked lane's pill, lighter
    /// than the track in both appearances as iOS's segmented controls.
    public static let laneTrack = Color(light: 0xE5E5EA, dark: 0x1C1C1E)
    public static let lanePill = Color(light: 0xFFFFFF, dark: 0x636366)
    /// A chat header's small WhatsApp | Texts switch, as design B's Fold view has it: in dark
    /// mode the picked lane is white on a darker pill and the other a light grey, so both
    /// read clearly (teal or blue on #636366 doesn't).
    public static let laneMiniPill = Color(light: 0xFFFFFF, dark: 0x404047)
    public static let laneMiniWhatsApp = Color(light: 0x087F92, dark: 0xFFFFFF)
    public static let laneMiniTexts = Color(uiColor: UIColor { $0.userInterfaceStyle == .dark ? .white : .systemBlue })
    public static let laneMiniOff = Color(uiColor: UIColor { $0.userInterfaceStyle == .dark ? UIColor(rgb: 0xC3C4CC) : .secondaryLabel })

    /// Grouped lists (Settings, Recents): the page behind the rows, and the rows.
    public static let groupedBackground = Color(uiColor: .systemGroupedBackground)
    public static let groupedRow = Color(uiColor: .secondarySystemGroupedBackground)

    /// The five avatar gradients, top to bottom, the same as Android's design B: blue, peach,
    /// teal, amber, lilac (none green). `Avatar.tint` picks one from the name, the same on both
    /// phones; the initials are white.
    public static let avatars: [(top: Color, bottom: Color)] = [
        (Color(rgb: 0x86BEFF), Color(rgb: 0x3C6BE6)),
        (Color(rgb: 0xFFB98A), Color(rgb: 0xEF6A8E)),
        (Color(rgb: 0x86E6E1), Color(rgb: 0x1C9DB5)),
        (Color(rgb: 0xFFD47A), Color(rgb: 0xF0891F)),
        (Color(rgb: 0xCDA8FF), Color(rgb: 0x7B57E0)),
    ]
    /// A number that isn't a contact, or a sender: grey.
    public static let avatarNumber: (top: Color, bottom: Color) = (Color(rgb: 0xBEC2CB), Color(rgb: 0x8C919C))

    /// An avatar's gradient: from the top a little left to the bottom a little right.
    static func avatarGradient(_ colours: (top: Color, bottom: Color)) -> LinearGradient {
        LinearGradient(colors: [colours.top, colours.bottom], startPoint: UnitPoint(x: 0.32, y: 0), endPoint: UnitPoint(x: 0.68, y: 1))
    }
}

extension Color {
    /// A colour that follows the light or dark appearance.
    init(light: UInt32, dark: UInt32) {
        self.init(uiColor: UIColor { traits in
            UIColor(rgb: traits.userInterfaceStyle == .dark ? dark : light)
        })
    }

    /// One colour in both appearances.
    init(rgb: UInt32) {
        self.init(uiColor: UIColor(rgb: rgb))
    }
}

extension UIColor {
    convenience init(rgb: UInt32) {
        self.init(
            red: CGFloat((rgb >> 16) & 0xFF) / 255,
            green: CGFloat((rgb >> 8) & 0xFF) / 255,
            blue: CGFloat(rgb & 0xFF) / 255,
            alpha: 1
        )
    }
}

/// Lists and forms on Link's grouped background, with Link's row colour.
struct LinkGroupedList: ViewModifier {
    func body(content: Content) -> some View {
        content
            .scrollContentBackground(.hidden)
            .background(LinkColor.groupedBackground)
    }
}

extension View {
    func linkGroupedList() -> some View { modifier(LinkGroupedList()) }

    /// Link's tint and screen background, as every top-level screen uses them.
    func linkScreen() -> some View {
        self
            .tint(LinkColor.primary)
            .background(LinkColor.surface.ignoresSafeArea())
    }
}
