import LinkKit
import SwiftUI

// Pieces the people screens share: the avatar, the line banner and search's bold match.

/// A person's round avatar: the contact's photo when the address book has one, else initials
/// on one of five tints for a contact, a person symbol for a number, a grey letter for a
/// sender's name ("Odido").
struct PersonAvatar: View {
    enum Look: Equatable {
        case person(String)
        case sender(String)
        case number

        /// A conversation's peer: the contact, a number, or a sender's name ("Odido").
        static func peer(_ peer: String, name: String?) -> Look {
            if let name { return .person(name) }
            return SMSRules.looksLikeNumber(peer) ? .number : .sender(peer)
        }
    }

    var look: Look
    var size: CGFloat = 40
    /// A dot at the top: an unseen missed call (red) or unread texts (blue).
    var dot: Color? = nil
    /// The address book's id: its photo replaces the initials.
    var contactId: String? = nil

    /// A contact's avatar when there's a name, else the number's.
    init(name: String?, contactId: String? = nil, size: CGFloat = 40, dot: Color? = nil) {
        self.look = name.map(Look.person) ?? .number
        self.size = size
        self.dot = dot
        self.contactId = name == nil ? nil : contactId
    }

    init(look: Look, size: CGFloat = 40, dot: Color? = nil) {
        self.look = look
        self.size = size
        self.dot = dot
    }

    var body: some View {
        PhotoAvatar(contactId: contactId, size: size) { initials }
            .overlay(alignment: .topTrailing) {
                if let dot {
                    Circle()
                        .fill(dot)
                        .frame(width: 10, height: 10)
                        .padding(2)
                        .background(Circle().fill(LinkColor.groupedRow))
                        .offset(x: 3, y: -3)
                }
            }
            .accessibilityHidden(true)
    }

    private var initials: some View {
        Circle()
            .fill(LinkColor.avatarGradient(colours))
            .frame(width: size, height: size)
            .overlay {
                switch look {
                case .person(let name):
                    Text(Avatar.initials(name))
                        .font(.system(size: size * (size > 60 ? 0.4 : 0.36), weight: size > 60 ? .regular : .semibold))
                        .foregroundStyle(.white)
                        .lineLimit(1)
                        .minimumScaleFactor(0.6)
                case .sender(let name):
                    Text(name.prefix(1).uppercased())
                        .font(.system(size: size * 0.42, weight: .semibold))
                        .foregroundStyle(.white)
                case .number:
                    Image(systemName: "person.fill")
                        .font(.system(size: size * 0.42, weight: .semibold))
                        .foregroundStyle(.white)
                }
            }
    }

    /// A contact's gradient by name; a number or a sender is grey.
    private var colours: (top: Color, bottom: Color) {
        if case .person(let name) = look { return LinkColor.avatars[Avatar.tint(name)] }
        return LinkColor.avatarNumber
    }
}

/// The line isn't ready (offline, paused, push not set up, the server's key changed): a
/// banner at the top of Contacts, Recents and Messages that opens Settings. Nothing when
/// the line is ready.
struct LineBanner: View {
    var status: LineStatus
    var onTap: () -> Void

    var body: some View {
        if let text = status.banner {
            Button(action: onTap) {
                HStack(spacing: 12) {
                    Image(systemName: Self.symbol(status))
                        .imageScale(.medium)
                        .foregroundStyle(Self.symbolColor(status))
                    Text(text)
                        .font(.subheadline)
                        .foregroundStyle(LinkColor.onSurface)
                        .multilineTextAlignment(.leading)
                        .fixedSize(horizontal: false, vertical: true)
                    Spacer(minLength: 0)
                    Image(systemName: "chevron.right")
                        .font(.footnote.weight(.semibold))
                        .foregroundStyle(LinkColor.outline)
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityHint("Opens Settings")
        }
    }

    static func symbol(_ status: LineStatus) -> String {
        switch status {
        case .offline: "icloud.slash"
        case .paused: "pause.circle.fill"
        case .pushNotSetUp: "bell.slash"
        case .pinMismatch: "exclamationmark.shield.fill"
        case .ready, .checking: "checkmark.circle"
        }
    }

    static func symbolColor(_ status: LineStatus) -> Color {
        switch status {
        case .paused: LinkColor.onWarnContainer
        case .pinMismatch: LinkColor.onErrorContainer
        default: LinkColor.onSurfaceVariant
        }
    }

    /// The banner's row: warn while paused, error while the server's key doesn't match.
    static func background(_ status: LineStatus) -> Color {
        switch status {
        case .paused: LinkColor.warnContainer
        case .pinMismatch: LinkColor.errorContainer
        default: LinkColor.surfaceContainerHigh
        }
    }
}

/// The line banner's section, for the top of a List.
struct LineBannerSection: View {
    var status: LineStatus
    var onTap: () -> Void

    var body: some View {
        if status.banner != nil {
            Section {
                LineBanner(status: status, onTap: onTap)
            }
            .listRowBackground(LineBanner.background(status))
        }
    }
}

/// Text with the part a search matched in bold: "**06 12**34 5678", "**An**na de Vries".
struct MatchText: View {
    var text: String
    var query: String
    var isNumber: Bool

    var body: some View {
        Text(attributed)
    }

    private var attributed: AttributedString {
        var out = AttributedString(text)
        guard !query.isEmpty, let range = ContactSearch.highlight(query, in: text, isNumber: isNumber),
              let bold = Range(range, in: out)
        else { return out }
        out[bold].inlinePresentationIntent = .stronglyEmphasized
        out[bold].foregroundColor = LinkColor.primary
        return out
    }
}

/// A round button with a symbol (a number's Message and Call, a search result's Call).
struct RoundIconButton: View {
    var symbol: String
    var label: String
    var enabled = true
    var action: () -> Void

    var body: some View {
        Button(action: action) {
            Image(systemName: symbol)
                .font(.system(size: 15, weight: .semibold))
                .foregroundStyle(enabled ? LinkColor.primary : LinkColor.onSurface.opacity(0.38))
                .frame(width: 34, height: 34)
                .background(Circle().fill(enabled ? LinkColor.primaryContainer.opacity(0.7) : LinkColor.onSurface.opacity(0.08)))
                .contentShape(Circle())
        }
        .buttonStyle(.borderless)
        .disabled(!enabled)
        .accessibilityLabel(label)
    }
}

/// The gear that opens Settings, at the top of Contacts, Recents and Messages.
struct SettingsButton: View {
    var action: () -> Void

    var body: some View {
        Button("Settings", systemImage: "gearshape", action: action)
    }
}
