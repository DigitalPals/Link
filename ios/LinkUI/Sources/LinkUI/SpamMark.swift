import LinkKit
import SwiftUI

/// "Suspected spam" next to the caller (contract 4.19): Google Phone on the Pixel flagged the
/// call. Amber like the other things that want a look, small and quiet; the caller's name or
/// number always stays beside it.
struct SpamMark: View {
    /// The call screens' size: a little larger than in a list.
    var large = false

    var body: some View {
        Label(SpamRules.label, systemImage: "exclamationmark.shield.fill")
            .font(large ? .subheadline.weight(.semibold) : .caption.weight(.semibold))
            .foregroundStyle(LinkColor.onWarnContainer)
            .labelStyle(SpamMarkLabelStyle(spacing: large ? 5 : 3))
            .padding(.horizontal, large ? 10 : 7)
            .padding(.vertical, large ? 4 : 2)
            .background(Capsule().fill(LinkColor.warnContainer))
            .lineLimit(1)
            // Large text in a list's narrow column: the mark grows only so far (like the keypad),
            // then gets a little smaller rather than wider than the row.
            .dynamicTypeSize(large ? ...DynamicTypeSize.accessibility5 : ...DynamicTypeSize.xxxLarge)
            .minimumScaleFactor(0.7)
            .accessibilityElement(children: .ignore)
            .accessibilityLabel(SpamRules.label)
    }
}

/// The caller with "Suspected spam" beside it when both fit whole, else the mark on the line
/// under it: the name or number never shortens to make room for the mark.
struct SpamBeside<Caller: View>: View {
    var spam: Bool
    @ViewBuilder var caller: () -> Caller

    var body: some View {
        if spam {
            ViewThatFits(in: .horizontal) {
                HStack(spacing: 6) {
                    caller()
                    SpamMark()
                }
                VStack(alignment: .leading, spacing: 3) {
                    caller()
                    SpamMark()
                }
            }
        } else {
            caller()
        }
    }
}

private struct SpamMarkLabelStyle: LabelStyle {
    var spacing: CGFloat

    func makeBody(configuration: Configuration) -> some View {
        HStack(spacing: spacing) {
            configuration.icon.imageScale(.small)
            configuration.title
        }
    }
}
