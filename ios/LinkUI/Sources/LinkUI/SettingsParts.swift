import LinkKit
import SwiftUI

/// "This iPhone", "All phones", "Pixel", "Server": who a change on a Settings page reaches,
/// at the page's top before anything is changed.
struct SettingsScopeChip: View {
    var scope: SettingsScope

    var body: some View {
        Label(scope.label, systemImage: Self.symbol(scope))
            .labelStyle(ScopeLabelStyle())
            .font(.footnote.weight(.semibold))
            .foregroundStyle(LinkColor.primary)
            .padding(.horizontal, 10)
            .padding(.vertical, 6)
            .background(LinkColor.groupedRow, in: Capsule())
            .fixedSize()
            .accessibilityElement(children: .ignore)
            .accessibilityLabel("Changes here apply to: \(scope.label)")
    }

    static func symbol(_ scope: SettingsScope) -> String {
        switch scope {
        case .thisPhone: "iphone"
        case .allPhones: "iphone.gen3.radiowaves.left.and.right"
        case .pixel: "smartphone"
        case .server: "server.rack"
        }
    }

    private struct ScopeLabelStyle: LabelStyle {
        func makeBody(configuration: Configuration) -> some View {
            HStack(spacing: 5) {
                configuration.icon.imageScale(.small)
                configuration.title
            }
        }
    }
}

extension View {
    /// Folded: the scope chip in the navigation bar of a Settings page.
    @ViewBuilder func settingsScopeChip(_ scope: SettingsScope?) -> some View {
        if let scope {
            toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    SettingsScopeChip(scope: scope)
                }
                .sharedBackgroundVisibility(.hidden)
            }
        } else {
            self
        }
    }
}

/// Under a shared page: whose phones a change reaches.
struct SettingsNotice: View {
    var scope: SettingsScope

    var body: some View {
        if let notice = scope.notice {
            HStack(alignment: .top, spacing: 10) {
                Image(systemName: "ipad.and.iphone")
                    .foregroundStyle(LinkColor.primary)
                    .accessibilityHidden(true)
                Text(notice)
                    .font(.footnote)
                    .foregroundStyle(LinkColor.onSurfaceVariant)
                    .fixedSize(horizontal: false, vertical: true)
            }
            .padding(.horizontal, 4)
            .accessibilityElement(children: .combine)
        }
    }
}

/// Unfolded, beside Settings' directory before a page is picked.
struct SettingsPlaceholder: View {
    var body: some View {
        ContentUnavailableView("Pick a setting", systemImage: "gearshape", description: Text("Its page opens here."))
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .background(LinkColor.groupedBackground)
            .toolbar(.hidden, for: .navigationBar)
    }
}

/// Quiet hours' picture: a canal at night, houses along the water with a few lit windows, a
/// crescent moon and stars, drawn to fill the card (the design's 338 × 151 scene, cut to fit).
struct NightScene: View {
    static let size = CGSize(width: 338, height: 151)

    private static let houses: [CGFloat] = [9, 16, 10, 19, 14, 24, 16, 24, 30, 18, 22, 32, 28, 40, 26, 34, 25]
    private static let houseColours: [UInt32] = [0x282965, 0x353780, 0x22245B, 0x484993]

    var body: some View {
        Canvas { context, size in
            let scale = max(size.width / Self.size.width, size.height / Self.size.height)
            context.translateBy(x: (size.width - Self.size.width * scale) / 2, y: (size.height - Self.size.height * scale) / 2)
            context.scaleBy(x: scale, y: scale)
            Self.draw(&context)
        }
        .accessibilityHidden(true)
    }

    private static func colour(_ rgb: UInt32, _ opacity: Double = 1) -> Color {
        Color(rgb: rgb).opacity(opacity)
    }

    private static func polygon(_ points: [(CGFloat, CGFloat)]) -> Path {
        Path { p in
            p.addLines(points.map { CGPoint(x: $0.0, y: $0.1) })
            p.closeSubpath()
        }
    }

    private static func draw(_ context: inout GraphicsContext) {
        // Sky, with a glow round the moon.
        context.fill(
            Path(CGRect(x: 0, y: 0, width: 338, height: 140)),
            with: .linearGradient(
                Gradient(stops: [
                    .init(color: colour(0x1B205F), location: 0), .init(color: colour(0x474A9C), location: 0.44),
                    .init(color: colour(0xAD8ED6), location: 0.72), .init(color: colour(0xF8A67E), location: 1),
                ]),
                startPoint: .zero, endPoint: CGPoint(x: 0, y: 140)
            )
        )
        context.fill(
            Path(ellipseIn: CGRect(x: 266 - 63, y: 43 - 63, width: 126, height: 126)),
            with: .radialGradient(
                Gradient(colors: [colour(0xDBDBFF, 0.38), colour(0xA8A9FF, 0)]),
                center: CGPoint(x: 266, y: 43), startRadius: 0, endRadius: 63
            )
        )
        // The crescent: a disc with a smaller one taken out of it.
        context.drawLayer { moon in
            moon.fill(Path(ellipseIn: CGRect(x: 251, y: 26, width: 40, height: 40)), with: .color(colour(0xFFF5CD)))
            moon.blendMode = .destinationOut
            moon.fill(Path(ellipseIn: CGRect(x: 262, y: 18, width: 38, height: 38)), with: .color(.black))
        }
        for i in 0..<27 {
            let x = CGFloat((i * 47) % 146 + 180)
            let y = CGFloat((i * 19) % 72 + 4)
            let r: CGFloat = i % 3 == 0 ? 1 : 0.6
            context.fill(Path(ellipseIn: CGRect(x: x - r, y: y - r, width: 2 * r, height: 2 * r)), with: .color(.white.opacity(0.72)))
        }
        for (x, y, s) in [(CGFloat(227), CGFloat(22), CGFloat(1)), (308, 38, 0.75)] {
            context.fill(
                polygon([(0, 0), (1, 4), (5, 5), (1, 6), (0, 10), (-1, 6), (-5, 5), (-1, 4)].map { (x + $0.0 * s, y + $0.1 * s) }),
                with: .color(.white)
            )
        }
        // The far side: roofs and a church spire.
        context.fill(
            polygon([
                (0, 97), (22, 89), (44, 97), (59, 85), (76, 95), (88, 95), (88, 82), (95, 82), (95, 95), (109, 95), (122, 87), (136, 95),
                (161, 82), (179, 92), (193, 92), (193, 74), (197, 74), (200, 54), (203, 74), (207, 74), (207, 91), (219, 91), (219, 80),
                (249, 80), (249, 90), (338, 90), (338, 126), (0, 126),
            ]),
            with: .color(colour(0x6261AB))
        )
        // The canal houses, each with its own gable and windows.
        for (i, h) in houses.enumerated() {
            let x = CGFloat(i * 20)
            let top = 126 - h
            let roof: [(CGFloat, CGFloat)] = switch i % 3 {
            case 0: [(0, 0), (3, 0), (3, -4), (6, -4), (6, -8), (12, -8), (12, -4), (15, -4), (15, 0), (18, 0)]
            case 1: [(0, 0), (9, -10), (18, 0)]
            default: [(0, 0), (4, -5), (14, -5), (18, 0)]
            }
            context.fill(
                polygon((roof + [(18, h), (0, h)]).map { (x + $0.0, top + $0.1) }),
                with: .color(colour(houseColours[i % 4]))
            )
            for j in 0..<(Int(h / 8) * 3) {
                let lit = (7 * i + 3 * j) % 5 < 2
                let window = CGRect(x: x + 3 + CGFloat(5 * (j % 3)), y: top + 3 + CGFloat(8 * (j / 3)), width: 2.6, height: 4)
                context.fill(Path(window), with: .color(colour(lit ? 0xFFCD90 : 0x9699DA, (i + j) % 3 == 0 ? 0.45 : 1)))
            }
        }
        // The water, with the lights' reflections.
        context.fill(Path(CGRect(x: 0, y: 125, width: 338, height: 28)), with: .color(colour(0x282D71)))
        let ripples: [(CGFloat, CGFloat, CGFloat)] = [
            (0, 130, 338), (7, 138, 46), (61, 143, 16), (97, 135, 30), (152, 141, 71), (226, 146, 23), (291, 136, 35),
        ]
        let glints: [(CGFloat, CGFloat, CGFloat)] = [
            (44, 133, 17), (47, 136, 7), (161, 133, 12), (164, 137, 15), (257, 133, 29), (250, 137, 25), (262, 141, 22), (269, 144, 9),
        ]
        for (lines, rgb, opacity) in [(ripples, UInt32(0x9299EE), 0.55), (glints, 0xF7C497, 0.8)] {
            var path = Path()
            for (x, y, w) in lines {
                path.move(to: CGPoint(x: x, y: y))
                path.addLine(to: CGPoint(x: x + w, y: y))
            }
            context.stroke(path, with: .color(colour(rgb, opacity)), lineWidth: 1)
        }
    }
}

/// Quiet hours' card: the night scene with whether they apply now ("On until 07:00").
struct QuietHoursCard: View {
    var label: String
    var status: String

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(label)
                .font(.footnote.weight(.semibold))
                .foregroundStyle(Color(rgb: 0xE2E4FF))
            Text(status)
                .font(.title2.weight(.bold))
                .foregroundStyle(.white)
                .lineLimit(2)
                .minimumScaleFactor(0.8)
        }
        .frame(maxWidth: .infinity, minHeight: 147, alignment: .topLeading)
        .padding(.horizontal, 16)
        .padding(.vertical, 18)
        .background { NightScene() }
        .background(Color(rgb: 0x26245D))
        .clipShape(RoundedRectangle(cornerRadius: 20, style: .continuous))
        .environment(\.colorScheme, .dark)
        .accessibilityElement(children: .combine)
    }
}
