import SwiftUI

/// The iPhone Duo's two screens, told apart by size class and shape, never by model:
/// a compact width (the outer screen, or the inner one in split view) gets one pane with
/// tabs; a regular width in landscape (the unfolded inner screen, 951 × 669 pt) gets two
/// panes, one on each side of the hinge down the middle (x = 455–495 pt).
public enum Fold {
    /// The hinge's width, with the half point of rounding either side.
    public static let hinge: CGFloat = 40

    /// Two panes side by side: true for a regular width in landscape.
    public static func isSplit(size: CGSize, horizontalSizeClass: UserInterfaceSizeClass?) -> Bool {
        horizontalSizeClass == .regular && size.width > size.height && size.width >= 700
    }

    /// The width of each pane, so that neither reaches the hinge in the middle: 455 pt at 951.
    public static func paneWidth(_ total: CGFloat) -> CGFloat {
        max(0, ((total - hinge) / 2).rounded(.down))
    }
}

extension EnvironmentValues {
    /// Set by the root (and by screenshot tests): the screen is unfolded, show two panes.
    @Entry public var foldSplit: Bool = false
    /// Set by the screenshot tests: told where the screens' essential controls (the keypad's
    /// status and call button, the call screens' answer and hang-up) are, in the window.
    @Entry public var layoutProbe: (@MainActor @Sendable (String, CGRect) -> Void)? = nil
}

extension View {
    /// Reports this view's frame in the window to `layoutProbe`, when a test set one.
    func probe(_ name: String) -> some View {
        modifier(Probe(name: name))
    }
}

private struct Probe: ViewModifier {
    var name: String
    @Environment(\.layoutProbe) private var probe

    func body(content: Content) -> some View {
        if let probe {
            content.onGeometryChange(for: CGRect.self) { $0.frame(in: .global) } action: { probe(name, $0) }
        } else {
            content
        }
    }
}

/// Two panes, each clear of the hinge in the middle of the window. The hinge is in the
/// middle of the screen, not of the safe area, so the panes are measured on the whole
/// width and each loses its side's safe-area inset.
struct FoldSplit<Left: View, Right: View>: View {
    @ViewBuilder var left: Left
    @ViewBuilder var right: Right

    var body: some View {
        GeometryReader { geo in
            let leading = geo.safeAreaInsets.leading
            let trailing = geo.safeAreaInsets.trailing
            let pane = Fold.paneWidth(geo.size.width + leading + trailing)
            HStack(spacing: 0) {
                left.frame(width: max(0, pane - leading))
                Spacer(minLength: 0)
                right.frame(width: max(0, pane - trailing))
            }
        }
    }
}

/// A one-column screen (enrollment, permissions, sign-out notices): as it is on the outer
/// screen, or unfolded with Link's mark on the left and the column on the right.
struct FoldAware<Content: View>: View {
    @Environment(\.foldSplit) private var split
    @ViewBuilder var content: Content

    var body: some View {
        if split {
            FoldSplit {
                BrandPane()
            } right: {
                content
            }
        } else {
            content
        }
    }
}

/// The left pane of the unfolded enrollment screens.
struct BrandPane: View {
    var body: some View {
        VStack(spacing: 0) {
            LinkMark(size: 96, corner: 28)
            Text("Link")
                .font(.largeTitle)
                .foregroundStyle(LinkColor.onSurface)
                .padding(.top, 24)
            Text("Your mobile number on this phone, through the Link server at home.")
                .font(.body)
                .foregroundStyle(LinkColor.onSurfaceVariant)
                .multilineTextAlignment(.center)
                .padding(.top, 10)
        }
        .padding(.horizontal, 40)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }
}
