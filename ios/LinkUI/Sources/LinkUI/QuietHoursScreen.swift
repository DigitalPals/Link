import LinkKit
import SwiftUI

/// What the Quiet hours screen shows: the choice and hours (Link's, with a change on its
/// way made on them), Link's own word on whether they apply now, and why a change failed.
public struct QuietHoursUiState: Sendable, Equatable {
    /// The mode and hours as the controls show them; nil before Link has answered.
    public var shown: QuietHoursGroup?
    /// "On now", "On until 07:00", "Starts at 22:30"; nil while off.
    public var status: String?
    /// Quiet hours apply now.
    public var active: Bool
    /// A change is on its way: the controls are off.
    public var saving: Bool
    /// The change on its way (its row shows a spinner).
    public var pending: QuietHoursChange?
    public var error: String?
    /// An older Link without settings.
    public var notFound: Bool
    /// "Amsterdam time": the zone the hours are in, Link's.
    public var zone: String?
    /// The assistant answers at once during quiet hours (`receptionist.during_quiet_hours`);
    /// nil hides the switch (a Link without the assistant, or with it off).
    public var assistantAnswers: Bool?
    /// Favourites ring through quiet hours (`ai.favourites_break_quiet`); nil hides the switch
    /// (a Link without Link AI's settings).
    public var favouritesRing: Bool?

    public init(
        shown: QuietHoursGroup?, status: String? = nil, active: Bool = false, saving: Bool = false, pending: QuietHoursChange? = nil,
        error: String? = nil, notFound: Bool = false, zone: String? = nil, assistantAnswers: Bool? = nil, favouritesRing: Bool? = nil
    ) {
        self.zone = zone
        self.favouritesRing = favouritesRing
        self.assistantAnswers = assistantAnswers
        self.shown = shown
        self.status = status
        self.active = active
        self.saving = saving
        self.pending = pending
        self.error = error
        self.notFound = notFound
    }

    /// From Link's settings (nil: none yet, or an older Link) and the group as shown. The
    /// status line is Link's: times in the settings' zone, not the phone's.
    public init(
        settings: SettingsResponse?, shown: QuietHoursGroup?, saving: Bool = false, pending: QuietHoursChange? = nil, error: String? = nil,
        notFound: Bool = false, assistantAnswers: Bool? = nil, favouritesRing: Bool? = nil
    ) {
        let q = settings?.quietHours
        self.init(
            shown: shown, status: settings.flatMap { SettingsRules.statusLine($0.quietHours, timeZone: $0.zone) }, active: q?.active ?? false,
            saving: saving, pending: pending, error: error, notFound: notFound, zone: settings.map { QuietHoursText.zone($0.zone) },
            assistantAnswers: assistantAnswers, favouritesRing: favouritesRing
        )
    }

    /// The mode as the controls show it.
    public var mode: QuietHoursMode { QuietHoursMode(rawValue: shown?.mode ?? "off") ?? .unknown }
}

public enum QuietHoursText {
    public static let title = "Quiet hours"
    public static let footnote =
        "Only Favourites can ring through if you allow it. Other calls go to the assistant or voicemail. Texts still arrive. "
        + "Messages the assistant takes wait in Recents without a notification."

    /// "Amsterdam time" for Europe/Amsterdam.
    public static func zone(_ zone: TimeZone) -> String {
        let city = zone.identifier.split(separator: "/").last.map { $0.replacingOccurrences(of: "_", with: " ") } ?? zone.identifier
        return "\(city) time"
    }

    /// The card's big line when Link hasn't said (off, or before it answers).
    public static func cardStatus(_ mode: QuietHoursMode, status: String?) -> String {
        if let status { return status }
        return switch mode {
        case .on: "On until turned off"
        case .scheduled: "Scheduled"
        default: "Off"
        }
    }

    public static let off = "Your usual call rules apply."

    /// The line under During quiet hours: where calls go while quiet hours apply.
    public static func whereCallsGo(favouritesRing: Bool, assistantAnswers: Bool) -> String {
        (favouritesRing ? "Other calls" : "All calls")
            + (assistantAnswers ? " go straight to the assistant. Its messages wait in Recents without a notification." : " go straight to voicemail.")
            + " Texts still arrive."
    }

    public static let favouritesTitle = "Let favourites ring"
    public static let assistantTitle = "Let the assistant answer"

    struct Choice: Identifiable {
        var mode: QuietHoursMode
        var title: String
        var subtitle: String
        var symbol: String
        var id: String { title }
    }

    /// The choice's rows: Off, On, Scheduled.
    static let modes = [
        Choice(mode: .off, title: "Off", subtitle: "Your phones ring as usual", symbol: "bell"),
        Choice(mode: .on, title: "On", subtitle: "Until you turn it off", symbol: "moon.fill"),
        Choice(mode: .scheduled, title: "Scheduled", subtitle: "Every day at the hours below", symbol: "clock"),
    ]
}

/// An `HH:MM` time as the wheel holds it: that time of day on 1 January 2001 in UTC, so no
/// zone or daylight-saving change moves it.
enum TimeOfDay {
    static let zone = TimeZone(identifier: "UTC")!

    static func date(_ time: String) -> Date {
        let (hour, minute) = SettingsRules.hourMinute(time) ?? (0, 0)
        return Date(timeIntervalSinceReferenceDate: TimeInterval(hour * 3600 + minute * 60))
    }

    static func text(_ date: Date) -> String {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = zone
        let c = calendar.dateComponents([.hour, .minute], from: date)
        return SettingsRules.time(hour: c.hour ?? 0, minute: c.minute ?? 0)
    }
}

/// Settings › Quiet hours: Off, On or Scheduled (every day from and until a time, in the
/// Link server's zone), shared by both phones. Each change is sent on its own; the controls
/// are off while it is on its way.
public struct QuietHoursScreen: View {
    enum Field: String, Identifiable {
        case from, until
        var id: String { rawValue }
    }

    var state: QuietHoursUiState
    /// Why a change can't be made, checked before it is sent ("Start and end can't be the same.").
    var check: (QuietHoursChange) -> String?
    var onChange: (QuietHoursChange) -> Void
    /// During quiet hours › Let the assistant answer.
    var onAssistant: (Bool) -> Void
    /// During quiet hours › Let favourites ring.
    var onFavourites: (Bool) -> Void

    @State private var editing: Field?

    public init(
        state: QuietHoursUiState, check: @escaping (QuietHoursChange) -> String? = { _ in nil },
        onChange: @escaping (QuietHoursChange) -> Void = { _ in }, onAssistant: @escaping (Bool) -> Void = { _ in },
        onFavourites: @escaping (Bool) -> Void = { _ in }
    ) {
        self.onFavourites = onFavourites
        self.state = state
        self.check = check
        self.onChange = onChange
        self.onAssistant = onAssistant
    }

    public var body: some View {
        Group {
            if let shown = state.shown {
                loaded(shown)
            } else if state.notFound {
                ContentUnavailableView(
                    "Quiet hours need a newer Link server",
                    systemImage: "info.circle",
                    description: Text("Update the call service on the server to use them.")
                )
            } else if let error = state.error {
                // Nothing read yet: the reason itself is the title (paused, can't reach, …).
                ContentUnavailableView(error, systemImage: "exclamationmark.circle")
            } else {
                placeholder
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(LinkColor.groupedBackground)
        .navigationTitle(QuietHoursText.title)
        .tint(LinkColor.primary)
        .sheet(item: $editing) { field in
            let time = field == .from ? state.shown?.from : state.shown?.until
            QuietHoursTimeSheet(
                title: field == .from ? "From" : "Until",
                time: time ?? "00:00",
                check: { check(field == .from ? .from($0) : .until($0)) },
                onSave: { value in
                    editing = nil
                    if value != time { onChange(field == .from ? .from(value) : .until(value)) }
                },
                onCancel: { editing = nil }
            )
        }
    }

    /// Grey rows in the shape of the three choices while the settings load, as Recents does.
    private var placeholder: some View {
        List {
            Section {
                ForEach(0..<3, id: \.self) { index in
                    HStack(spacing: 14) {
                        Circle().fill(LinkColor.surfaceContainerHighest).frame(width: 24, height: 24).frame(width: 28)
                        VStack(alignment: .leading, spacing: 8) {
                            Capsule().fill(LinkColor.surfaceContainerHighest).frame(width: [56, 44, 96][index], height: 14)
                            Capsule().fill(LinkColor.surfaceContainerHighest).frame(width: [170, 140, 200][index], height: 12)
                        }
                    }
                    .padding(.vertical, 4)
                }
            }
            .listRowBackground(LinkColor.groupedRow)
            .accessibilityElement(children: .ignore)
            .accessibilityLabel("Loading quiet hours")
        }
        .listStyle(.insetGrouped)
        .linkGroupedList()
    }

    /// The night card with whether they apply now, Off · On · Scheduled, the hours, and what
    /// happens to calls meanwhile; then whose phones the change reaches.
    private func loaded(_ shown: QuietHoursGroup) -> some View {
        List {
            Section {
                // The card and the choice are one row on the page's own colour, as the design.
                VStack(spacing: 14) {
                    QuietHoursCard(
                        label: state.mode == .scheduled ? "Every day" : QuietHoursText.title,
                        status: QuietHoursText.cardStatus(state.mode, status: state.status)
                    )
                    Picker(QuietHoursText.title, selection: Binding(get: { state.mode }, set: { onChange(.mode($0)) })) {
                        ForEach(QuietHoursText.modes) { choice in
                            Text(choice.title).tag(choice.mode)
                        }
                    }
                    .pickerStyle(.segmented)
                    .disabled(state.saving)
                    .accessibilityValue(QuietHoursText.modes.first { $0.mode == state.mode }?.subtitle ?? "")
                    .probe("quiet hours mode")
                }
                .listRowInsets(EdgeInsets())
                .listRowBackground(Color.clear)
                .listRowSeparator(.hidden)
            }
            if let error = state.error {
                Section {
                    Banner(symbol: "exclamationmark.circle.fill", text: error)
                        .foregroundStyle(LinkColor.onErrorContainer)
                        .accessibilityLabel("Error: \(error)")
                }
                .listRowBackground(LinkColor.errorContainer)
            }
            if state.mode == .scheduled {
                Section {
                    timeRow("From", shown.from, field: .from)
                    timeRow("Until", shown.until, field: .until)
                } header: {
                    HStack {
                        Text("Schedule")
                        Spacer()
                        if let zone = state.zone {
                            Text(zone).textCase(nil)
                        }
                    }
                }
                .listRowBackground(LinkColor.groupedRow)
            }
            if state.mode == .off {
                Section {
                } footer: {
                    Text(QuietHoursText.off)
                }
            } else if state.favouritesRing == nil && state.assistantAnswers == nil {
                Section {
                } footer: {
                    Text(QuietHoursText.footnote)
                }
            } else {
                Section {
                    if let favourites = state.favouritesRing {
                        Toggle(isOn: Binding(get: { favourites }, set: { onFavourites($0) })) {
                            Text(QuietHoursText.favouritesTitle).foregroundStyle(LinkColor.onSurface)
                        }
                        .disabled(state.saving)
                        .accessibilityValue(favourites ? "On" : "Off")
                    }
                    if let answers = state.assistantAnswers {
                        Toggle(isOn: Binding(get: { answers }, set: { onAssistant($0) })) {
                            Text(QuietHoursText.assistantTitle).foregroundStyle(LinkColor.onSurface)
                        }
                        .disabled(state.saving)
                        .accessibilityValue(answers ? "On" : "Off")
                    }
                } header: {
                    Text("During quiet hours")
                } footer: {
                    Text(QuietHoursText.whereCallsGo(favouritesRing: state.favouritesRing == true, assistantAnswers: state.assistantAnswers == true))
                }
                .listRowBackground(LinkColor.groupedRow)
            }
            Section { SettingsNotice(scope: .allPhones) }
                .listRowBackground(Color.clear)
                .listRowInsets(EdgeInsets(top: 0, leading: 16, bottom: 0, trailing: 16))
        }
        .listStyle(.insetGrouped)
        .linkGroupedList()
        .animation(.default, value: state.mode)
    }

    /// "From      22:30": the time in a grey box, as iOS shows a time to change; a tap opens
    /// the wheel.
    private func timeRow(_ title: String, _ time: String, field: Field) -> some View {
        Button { editing = field } label: {
            HStack {
                Text(title).foregroundStyle(LinkColor.onSurface)
                Spacer()
                if state.saving, state.pending == (field == .from ? .from(time) : .until(time)) {
                    ProgressView().padding(.trailing, 8).accessibilityLabel("Saving")
                }
                Text(time)
                    .font(.body.monospacedDigit())
                    .foregroundStyle(state.saving ? LinkColor.onSurfaceVariant : LinkColor.onSurface)
                    .padding(.horizontal, 12)
                    .padding(.vertical, 6)
                    .background(LinkColor.surfaceContainerHighest, in: RoundedRectangle(cornerRadius: 8, style: .continuous))
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .disabled(state.saving)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(title)
        .accessibilityValue(time)
        .accessibilityHint("Changes the time")
        .accessibilityAddTraits(.isButton)
    }
}

/// From or Until: a 24-hour wheel, then Save. A time that can't be used ("Start and end
/// can't be the same.") is said here and nothing is sent.
public struct QuietHoursTimeSheet: View {
    var title: String
    var check: (String) -> String?
    var onSave: (String) -> Void
    var onCancel: () -> Void

    @State private var draft: Date
    @State private var error: String?

    public init(
        title: String, time: String, error: String? = nil, check: @escaping (String) -> String? = { _ in nil },
        onSave: @escaping (String) -> Void = { _ in }, onCancel: @escaping () -> Void = {}
    ) {
        self.title = title
        self.check = check
        self.onSave = onSave
        self.onCancel = onCancel
        _draft = State(initialValue: TimeOfDay.date(time))
        _error = State(initialValue: error)
    }

    public var body: some View {
        DialogSheet(title: title) {
            DatePicker(title, selection: $draft, displayedComponents: .hourAndMinute)
                .datePickerStyle(.wheel)
                .labelsHidden()
                .frame(maxWidth: .infinity)
                // A 24-hour wheel whatever the phone's region, and no zone to shift the time.
                .environment(\.locale, Locale(identifier: "en_GB"))
                .environment(\.timeZone, TimeOfDay.zone)
                .onChange(of: draft) { error = nil }
            if let error {
                Text(error)
                    .foregroundStyle(LinkColor.error)
                    .accessibilityLabel("Error: \(error)")
            }
        } actions: {
            Button("Save") {
                let time = TimeOfDay.text(draft)
                if let refusal = check(time) {
                    error = refusal
                } else {
                    onSave(time)
                }
            }
            .buttonStyle(WideButtonStyle())
            Button("Cancel", action: onCancel)
                .buttonStyle(WideButtonStyle(prominent: false))
        }
    }
}

/// Beside the keypad's line chip while quiet hours apply: a forgotten "On" shows outside
/// Settings. A tap opens Quiet hours.
struct QuietHoursChip: View {
    var body: some View {
        HStack(spacing: 6) {
            Image(systemName: "moon.fill")
                .imageScale(.small)
            Text(QuietHoursText.title)
                .font(.subheadline.weight(.medium))
        }
        .foregroundStyle(LinkColor.onQuietContainer)
        .padding(.horizontal, 14)
        .frame(minHeight: 34)
        .background(LinkColor.quietContainer, in: Capsule())
        .accessibilityElement(children: .combine)
        .accessibilityLabel("Quiet hours on: your phones won't ring")
    }
}
