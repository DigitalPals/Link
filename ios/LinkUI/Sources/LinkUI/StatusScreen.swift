import LinkKit
import SwiftUI

// MARK: - The signal bars

/// The Pixel's reception: its network ("4G") and four rising bars with `bars.bars` filled,
/// a slash for no service, faded when not current. VoiceOver reads `bars.description`.
public struct SignalBars: View {
    var bars: StatusRules.Bars
    var height: CGFloat
    var showsLabel: Bool

    public init(bars: StatusRules.Bars, height: CGFloat = 14, showsLabel: Bool = true) {
        self.bars = bars
        self.height = height
        self.showsLabel = showsLabel
    }

    public var body: some View {
        HStack(spacing: height / 5) {
            if showsLabel, let label = bars.label {
                Text(label)
                    .font(.system(size: height * 0.8, weight: .bold))
                    .foregroundStyle(LinkColor.onSurfaceVariant)
            }
            Canvas { context, size in
                let count = 4
                let gap = size.width * 0.1
                let w = (size.width - gap * CGFloat(count - 1)) / CGFloat(count)
                for i in 0..<count {
                    let h = size.height * CGFloat(i + 1) / CGFloat(count)
                    let rect = CGRect(x: CGFloat(i) * (w + gap), y: size.height - h, width: w, height: h)
                    let colour = i < bars.bars ? LinkColor.onSurfaceVariant : LinkColor.onSurfaceVariant.opacity(0.28)
                    context.fill(Path(roundedRect: rect, cornerRadius: w * 0.3), with: .color(colour))
                }
                if bars.noService {
                    var slash = Path()
                    slash.move(to: .zero)
                    slash.addLine(to: CGPoint(x: size.width, y: size.height))
                    let stroke = size.height * 0.13
                    context.stroke(slash, with: .color(LinkColor.surface), style: StrokeStyle(lineWidth: stroke * 2.2, lineCap: .round))
                    context.stroke(slash, with: .color(LinkColor.onSurfaceVariant), style: StrokeStyle(lineWidth: stroke, lineCap: .round))
                }
            }
            .frame(width: height * 1.15, height: height)
        }
        .opacity(bars.dim ? 0.45 : 1)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(bars.description)
    }
}

/// The bars in the lists' toolbars, beside the gear: they open Status.
struct SignalButton: View {
    var bars: StatusRules.Bars
    var action: () -> Void

    var body: some View {
        Button(action: action) {
            SignalBars(bars: bars)
                .padding(.horizontal, 4)
                .frame(minHeight: 44)
        }
        .accessibilityLabel(bars.description)
        .accessibilityHint("Opens Status")
    }
}

// MARK: - The Status screen

/// What the Status screen shows: Link's last answer, and how current it is.
public struct StatusUiState: Equatable {
    public var status: StatusResponse?
    /// 404: an older Link without `GET /v1/status`.
    public var notFound: Bool
    public var unreachable: Bool
    public var paused: Bool
    /// No answer lately: the last one is shown faded, with when it came.
    public var stale: Bool
    /// Link's clock at the last answer, and now.
    public var answeredAt: Date?
    public var serverNow: Date
    public var timeZone: TimeZone

    public init(
        status: StatusResponse?, notFound: Bool = false, unreachable: Bool = false, paused: Bool = false, stale: Bool = false,
        answeredAt: Date? = nil, serverNow: Date, timeZone: TimeZone = .current
    ) {
        self.status = status
        self.notFound = notFound
        self.unreachable = unreachable
        self.paused = paused
        self.stale = stale
        self.answeredAt = answeredAt
        self.serverNow = serverNow
        self.timeZone = timeZone
    }
}

/// Link's health on one page (contract 4.11): the mobile line through the Pixel with its last
/// 24 hours, the Pixel itself, the Link server and every phone. Each part is green, amber or
/// red, in words too. Read-only.
public struct StatusScreen: View {
    var state: StatusUiState

    public init(state: StatusUiState) {
        self.state = state
    }

    public var body: some View {
        Group {
            if let status = state.status {
                loaded(status)
            } else if state.notFound {
                ContentUnavailableView(
                    "Status needs a newer Link server",
                    systemImage: "info.circle",
                    description: Text("Update the call service on the server to see it here.")
                )
            } else if state.unreachable || state.paused {
                ContentUnavailableView(
                    state.paused ? "This phone is paused" : "Can't reach Link",
                    systemImage: "icloud.slash",
                    description: Text(state.paused
                        ? "Status shows again when the server turns this phone back on."
                        : "Status shows when Link answers. This phone may be away from home without Tailscale.")
                )
            } else {
                ProgressView().accessibilityLabel("Loading")
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(LinkColor.groupedBackground)
        .navigationTitle("Status")
        .tint(LinkColor.primary)
    }

    private func loaded(_ status: StatusResponse) -> some View {
        List {
            if state.stale {
                Section {
                    Banner(symbol: "exclamationmark.triangle.fill", title: "Not current", text: staleText)
                        .foregroundStyle(LinkColor.onWarnContainer)
                        .listRowBackground(LinkColor.warnContainer)
                }
            }
            Group {
                mobile(status.gateway)
                pixel(status.gateway)
                server(status)
                Section {
                    ForEach(Array(status.phones.enumerated()), id: \.offset) { _, phone in
                        line(StatusRules.phone(phone), symbol: phone.platform == "ios" ? "iphone" : "smartphone")
                    }
                } header: {
                    header("Phones", StatusRules.phonesTone(status.phones))
                }
                .listRowBackground(LinkColor.groupedRow)
            }
            .opacity(state.stale ? 0.45 : 1)
        }
        .listStyle(.insetGrouped)
        .linkGroupedList()
    }

    private var staleText: String {
        if state.paused { return "This phone is paused on the server." }
        guard let at = state.answeredAt else { return "Link hasn't answered lately." }
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_GB")
        f.timeZone = state.timeZone
        f.dateFormat = "HH:mm"
        return "Link hasn't answered since \(f.string(from: at)). This is what it said then."
    }

    // MARK: Sections

    private func mobile(_ gateway: GatewayHealth) -> some View {
        let head = StatusRules.mobile(gateway)
        return Section {
            HStack(spacing: 16) {
                if let bars = StatusRules.bars(gateway, stale: false) {
                    SignalBars(bars: bars, height: 28)
                        .accessibilityHidden(true)
                }
                VStack(alignment: .leading, spacing: 2) {
                    Text(head.value).font(.body.weight(.semibold)).foregroundStyle(LinkColor.onSurface)
                    if let details = StatusRules.details(gateway.radio) {
                        Text(details).font(.subheadline).foregroundStyle(LinkColor.onSurfaceVariant)
                    }
                }
            }
            .padding(.vertical, 4)
            .accessibilityElement(children: .combine)
            if gateway.stateValue.paired {
                let summary = StatusRules.stripSummary(gateway.radioHistory, serverNow: state.serverNow, timeZone: state.timeZone)
                VStack(alignment: .leading, spacing: 6) {
                    Text("Last 24 hours").font(.subheadline.weight(.medium)).foregroundStyle(LinkColor.onSurfaceVariant)
                    HistoryStrip(slots: StatusRules.strip(gateway.radioHistory, serverNow: state.serverNow))
                        .accessibilityLabel(summary)
                    HStack {
                        Text("24 h ago")
                        Spacer()
                        Text("Now")
                    }
                    .font(.caption)
                    .foregroundStyle(LinkColor.onSurfaceVariant)
                    .accessibilityHidden(true)
                    Text(summary)
                        .font(.footnote)
                        .foregroundStyle(LinkColor.onSurfaceVariant)
                        .accessibilityHidden(true)
                }
                .padding(.vertical, 4)
            }
        } header: {
            header("Mobile line", head.tone)
        }
        .listRowBackground(LinkColor.groupedRow)
    }

    private func pixel(_ gateway: GatewayHealth) -> some View {
        Section {
            if gateway.stateValue.paired {
                line(StatusRules.connection(gateway, serverNow: state.serverNow, timeZone: state.timeZone), symbol: "smartphone")
                line(StatusRules.route("Calls", gateway.callsValue), symbol: "phone.fill")
                line(StatusRules.route("Texts", gateway.smsValue), symbol: "message.fill")
                if gateway.online {
                    line(StatusRules.battery(gateway.battery), symbol: "battery.75percent")
                    line(StatusRules.temperature(gateway.battery), symbol: "thermometer.medium")
                }
                line(StatusRules.Row("Version", gateway.appVersion.map { "Link Gateway \($0)" } ?? "Not reported"), symbol: "info.circle")
            } else {
                Text("Calls and texts need a Pixel. Pair one in Link › Link Gateway on Android.")
                    .font(.subheadline)
                    .foregroundStyle(LinkColor.onSurfaceVariant)
            }
        } header: {
            header("Pixel", StatusRules.pixelTone(gateway))
        }
        .listRowBackground(LinkColor.groupedRow)
    }

    private func server(_ status: StatusResponse) -> some View {
        let server = status.server
        return Section {
            line(StatusRules.Row("Version", "Link \(server.version) · \(StatusRules.upSince(server, serverNow: state.serverNow, timeZone: state.timeZone))"), symbol: "server.rack")
            line(StatusRules.asterisk(server), symbol: "link")
            line(StatusRules.storage(server), symbol: "internaldrive")
            line(StatusRules.line(status.line), symbol: "phone.fill")
            line(StatusRules.texts(status.line), symbol: "message.fill")
            line(StatusRules.Row("Calls now", "\(server.activeCalls)"), symbol: "phone.connection")
            ForEach(StatusRules.issues(status.line), id: \.self) { text in
                Banner(symbol: "exclamationmark.triangle.fill", text: text)
                    .foregroundStyle(LinkColor.onWarnContainer)
                    .listRowBackground(LinkColor.warnContainer)
            }
        } header: {
            header("Link server", StatusRules.serverTone(server, status.line))
        }
        .listRowBackground(LinkColor.groupedRow)
    }

    // MARK: Pieces

    private func line(_ row: StatusRules.Row, symbol: String) -> some View {
        SettingsRow(symbol: symbol, title: row.title, subtitle: row.value) {
            if row.tone != .none {
                Circle()
                    .fill(colour(row.tone))
                    .frame(width: 10, height: 10)
                    .accessibilityLabel(StatusRules.word(row.tone) ?? "")
            }
        }
    }

    /// A section's title and, at its end, its colour in words.
    private func header(_ title: String, _ tone: StatusRules.Tone) -> some View {
        HStack {
            Text(title)
            Spacer()
            if let word = StatusRules.word(tone) {
                HStack(spacing: 6) {
                    Circle().fill(colour(tone)).frame(width: 8, height: 8)
                    Text(word).foregroundStyle(colour(tone))
                }
            }
        }
        .accessibilityElement(children: .combine)
        .accessibilityAddTraits(.isHeader)
    }
}

/// 288 five-minute slots, oldest first: green, amber, red, or the track where Link has nothing.
struct HistoryStrip: View {
    var slots: [StatusRules.Tone?]

    var body: some View {
        Canvas { context, size in
            let w = size.width / CGFloat(max(slots.count, 1))
            for (i, tone) in slots.enumerated() {
                guard let tone, tone != .none else { continue }
                // Slightly wider than a slot, so neighbours join without hairline gaps.
                context.fill(Path(CGRect(x: CGFloat(i) * w, y: 0, width: w + 0.5, height: size.height)), with: .color(colour(tone)))
            }
        }
        .frame(height: 18)
        .background(LinkColor.surfaceContainerHighest)
        .clipShape(RoundedRectangle(cornerRadius: 4))
        .accessibilityElement()
    }
}

private func colour(_ tone: StatusRules.Tone) -> Color {
    switch tone {
    case .good: LinkColor.ok
    case .warn: LinkColor.warn
    case .bad: LinkColor.error
    case .none: LinkColor.outline
    }
}
