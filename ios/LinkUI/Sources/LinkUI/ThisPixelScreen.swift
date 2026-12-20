import LinkKit
import SwiftUI

/// What This Pixel shows: Link's last answer with the change on its way made on it, and how
/// current it is.
public struct ThisPixelUiState: Equatable {
    public var status: GatewayStatus?
    /// The saved choices as shown: Link's, with the change on its way made on them.
    public var shown: PixelManagement?
    /// A change is on its way: the controls are off.
    public var saving: Bool
    /// The change on its way (Apply again and Restore show a spinner).
    public var pending: PixelChange?
    public var error: String?
    /// 404: an older Link without `GET /v1/gateway`.
    public var notFound: Bool
    public var unreachable: Bool
    public var paused: Bool
    /// No answer lately: the last one is shown faded, with when it came; the controls are off.
    public var stale: Bool
    /// Seconds since Link's last answer (the report's age grows with it).
    public var sinceAnswer: TimeInterval
    /// Link's clock at the last answer, and now.
    public var answeredAt: Date?
    public var serverNow: Date
    public var timeZone: TimeZone

    public init(
        status: GatewayStatus?, shown: PixelManagement? = nil, saving: Bool = false, pending: PixelChange? = nil, error: String? = nil,
        notFound: Bool = false, unreachable: Bool = false, paused: Bool = false, stale: Bool = false, sinceAnswer: TimeInterval = 0,
        answeredAt: Date? = nil, serverNow: Date, timeZone: TimeZone = .current
    ) {
        self.status = status
        self.shown = shown ?? status?.managed
        self.saving = saving
        self.pending = pending
        self.error = error
        self.notFound = notFound
        self.unreachable = unreachable
        self.paused = paused
        self.stale = stale
        self.sinceAnswer = sinceAnswer
        self.answeredAt = answeredAt
        self.serverNow = serverNow
        self.timeZone = timeZone
    }

    public var pixelFresh: Bool { !stale && PixelRules.fresh(status, sinceAnswer: sinceAnswer) }
}

/// Settings › Gateway › This Pixel (docs/pixel-management.md): three switches saved on Link and
/// applied by Link Gateway, each with what the Pixel does now; Apply again and Restore previous
/// settings; then the Pixel's own health from its last report. The same page as Android's.
public struct ThisPixelScreen: View {
    var state: ThisPixelUiState
    var onChange: (PixelChange) -> Void

    public init(state: ThisPixelUiState, onChange: @escaping (PixelChange) -> Void = { _ in }) {
        self.state = state
        self.onChange = onChange
    }

    public var body: some View {
        Group {
            if let status = state.status, let shown = state.shown {
                loaded(status, shown)
            } else if state.notFound {
                ContentUnavailableView(
                    "This Pixel needs a newer Link server",
                    systemImage: "info.circle",
                    description: Text("Update the call service on the server to manage the Pixel here.")
                )
            } else if state.status != nil {
                ContentUnavailableView(
                    "No Pixel to manage",
                    systemImage: "smartphone",
                    description: Text("Link manages a paired Pixel. The Link app on Android pairs one.")
                )
            } else if state.unreachable || state.paused {
                ContentUnavailableView(
                    state.paused ? "This phone is paused" : "Can't reach Link",
                    systemImage: "icloud.slash",
                    description: Text(state.paused
                        ? "This Pixel shows again when the server turns this phone back on."
                        : "This Pixel shows when Link answers. This phone may be away from home without Tailscale.")
                )
            } else {
                ProgressView().accessibilityLabel("Loading")
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(LinkColor.groupedBackground)
        .navigationTitle(PixelRules.title)
        .tint(LinkColor.primary)
    }

    private func loaded(_ status: GatewayStatus, _ m: PixelManagement) -> some View {
        let fresh = state.pixelFresh
        let off = state.saving || state.stale
        return List {
            if state.stale {
                Section {
                    Banner(symbol: "exclamationmark.triangle.fill", title: "Not current", text: staleText)
                        .foregroundStyle(LinkColor.onWarnContainer)
                        .listRowBackground(LinkColor.warnContainer)
                }
            }
            if fresh && PixelRules.needsConsent(m) {
                Section {
                    Banner(symbol: "hand.raised.fill", title: PixelRules.consentTitle, text: PixelRules.consentText)
                        .foregroundStyle(LinkColor.onWarnContainer)
                        .listRowBackground(LinkColor.warnContainer)
                        .probe("consent")
                }
            }
            Group {
                Section {
                    ForEach(PixelSetting.allCases, id: \.self) { setting in
                        settingRow(setting, m, fresh: fresh, disabled: off)
                    }
                    if PixelRules.offersReapply(m, pixelFresh: fresh) {
                        Button { onChange(.reapply) } label: {
                            actionRow(PixelRules.reapply, line: PixelRules.reapplyLine, symbol: "arrow.clockwise", busy: state.pending == .reapply)
                        }
                        .disabled(off)
                        .accessibilityLabel(PixelRules.reapply)
                        .accessibilityHint(PixelRules.reapplyLine)
                        .probe("apply again")
                    }
                    if m.anyOn || state.pending == .restore {
                        Button { onChange(.restore) } label: {
                            actionRow(PixelRules.restore, line: PixelRules.restoreLine, symbol: "arrow.uturn.backward", busy: state.pending == .restore)
                        }
                        .disabled(off)
                        .accessibilityLabel(PixelRules.restore)
                        .accessibilityHint(PixelRules.restoreLine)
                        .probe("restore")
                    }
                    if let error = state.error {
                        Text(error)
                            .font(.subheadline)
                            .foregroundStyle(LinkColor.error)
                            .accessibilityLabel("Error: \(error)")
                    }
                } header: {
                    HStack {
                        Text("Saved on Link")
                        if state.saving {
                            Spacer()
                            ProgressView().controlSize(.small).accessibilityLabel("Saving")
                        }
                    }
                } footer: {
                    Text(PixelRules.footer)
                }
                .listRowBackground(LinkColor.groupedRow)
                health(status, m)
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

    // MARK: The switches

    /// A switch: its name, what it covers, and what the Pixel does now.
    private func settingRow(_ setting: PixelSetting, _ m: PixelManagement, fresh: Bool, disabled: Bool) -> some View {
        let on = m.saved(setting)
        let actual = PixelRules.actualLine(PixelRules.actual(setting, m, pixelFresh: fresh))
        return Toggle(isOn: Binding(get: { on }, set: { onChange(.set(setting, $0)) })) {
            HStack(alignment: .firstTextBaseline, spacing: 14) {
                Image(systemName: PixelRules.symbol(setting))
                    .foregroundStyle(LinkColor.onSurfaceVariant)
                    .frame(width: 28)
                    .accessibilityHidden(true)
                VStack(alignment: .leading, spacing: 3) {
                    Text(PixelRules.name(setting)).font(.body).foregroundStyle(LinkColor.onSurface)
                    Text(PixelRules.scope(setting))
                        .font(.subheadline)
                        .foregroundStyle(LinkColor.onSurfaceVariant)
                        .fixedSize(horizontal: false, vertical: true)
                    HStack(spacing: 6) {
                        if actual.tone != .none {
                            Circle().fill(toneColour(actual.tone)).frame(width: 8, height: 8)
                        }
                        Text(actual.text)
                            .font(.subheadline.weight(.medium))
                            .foregroundStyle(actual.tone == .warn ? LinkColor.warn : LinkColor.onSurfaceVariant)
                    }
                    .padding(.top, 1)
                }
            }
            .padding(.vertical, 2)
            .accessibilityElement(children: .combine)
        }
        .disabled(disabled)
        .accessibilityValue(on ? "On" : "Off")
        .probe(setting.rawValue)
    }

    private func actionRow(_ title: String, line: String, symbol: String, busy: Bool) -> some View {
        HStack(spacing: 14) {
            Group {
                if busy {
                    ProgressView().controlSize(.small)
                } else {
                    Image(systemName: symbol)
                }
            }
            .frame(width: 28)
            .foregroundStyle(LinkColor.primary)
            .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 2) {
                Text(title).font(.body).foregroundStyle(LinkColor.primary)
                Text(line)
                    .font(.subheadline)
                    .foregroundStyle(LinkColor.onSurfaceVariant)
                    .fixedSize(horizontal: false, vertical: true)
            }
            Spacer(minLength: 0)
        }
        .padding(.vertical, 2)
        .contentShape(Rectangle())
    }

    // MARK: The Pixel's health

    private func health(_ status: GatewayStatus, _ m: PixelManagement) -> some View {
        let last = PixelRules.lastReport(status, sinceAnswer: state.sinceAnswer, serverNow: state.serverNow, timeZone: state.timeZone)
        let rows = state.pixelFresh ? m.report.map(PixelRules.health) ?? [] : []
        return Section {
            line(last, symbol: "dot.radiowaves.left.and.right")
            if !rows.isEmpty {
                ForEach(Array(rows.enumerated()), id: \.offset) { i, row in
                    line(row, symbol: Self.healthSymbols[i])
                }
            } else if state.pixelFresh {
                Text(notReportedText(status))
                    .font(.subheadline)
                    .foregroundStyle(LinkColor.onSurfaceVariant)
            }
        } header: {
            header("The Pixel", PixelRules.tone([last] + rows))
        } footer: {
            if !rows.isEmpty { Text(PixelRules.countersNote) }
        }
        .listRowBackground(LinkColor.groupedRow)
    }

    /// The health rows' symbols, in `PixelRules.health`'s order.
    private static let healthSymbols = [
        "lock.shield", "lock.open", "exclamationmark.shield", "powerplug", "smartphone", "sun.max", "bolt.fill",
    ]

    private func notReportedText(_ status: GatewayStatus) -> String {
        let version = status.appVersion.map { "Link Gateway \($0)" } ?? "This Link Gateway"
        return "\(version) didn’t report these settings. Check for an update if this continues."
    }

    private func line(_ row: StatusRules.Row, symbol: String) -> some View {
        SettingsRow(symbol: symbol, title: row.title, subtitle: row.value) {
            if row.tone != .none {
                Circle()
                    .fill(toneColour(row.tone))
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
                    Circle().fill(toneColour(tone)).frame(width: 8, height: 8)
                    Text(word).foregroundStyle(toneColour(tone))
                }
            }
        }
        .accessibilityElement(children: .combine)
        .accessibilityAddTraits(.isHeader)
    }
}

private func toneColour(_ tone: StatusRules.Tone) -> Color {
    switch tone {
    case .good: LinkColor.ok
    case .warn: LinkColor.warn
    case .bad: LinkColor.error
    case .none: LinkColor.outline
    }
}
