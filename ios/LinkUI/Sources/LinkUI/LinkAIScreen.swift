import LinkKit
import SwiftUI

/// Settings › Link AI: this month's OpenAI use and what needs a look, who rings and who reaches
/// the assistant, the known numbers, how long transcripts stay, and the cost estimate's budget
/// and rate. The settings are Link's, shared by every phone; a change on its way is made on them.
public struct LinkAIUiState: Sendable, Equatable {
    /// Link's `ai` group with the change on its way; nil hides the settings (before Link has
    /// answered, and on a Link without them).
    public var settings: AISettings?
    public var status: AIStatus?
    /// A Link without `GET /v1/ai/status`.
    public var statusNotFound: Bool
    /// The last status read failed.
    public var statusFailed: Bool
    /// A change is on its way (in any group): the controls are off.
    public var saving: Bool
    /// This screen's own change is on its way: the spinner shows.
    public var sending: Bool
    public var error: String?
    /// The favourites (E.164): known numbers that are favourites say the favourites rule applies.
    public var favourites: Set<String>
    /// Names for known numbers from this phone's contacts, shown only here.
    public var names: [String: String]
    /// The Assistant's suspected spam switch (contract 4.19); nil hides it.
    public var spamToAssistant: Bool?

    public init(
        settings: AISettings? = nil, status: AIStatus? = nil, statusNotFound: Bool = false, statusFailed: Bool = false, saving: Bool = false,
        sending: Bool = false, error: String? = nil, favourites: Set<String> = [], names: [String: String] = [:], spamToAssistant: Bool? = nil
    ) {
        self.settings = settings
        self.status = status
        self.statusNotFound = statusNotFound
        self.statusFailed = statusFailed
        self.saving = saving
        self.sending = sending
        self.error = error
        self.favourites = favourites
        self.names = names
        self.spamToAssistant = spamToAssistant
    }

    /// What needs a look, in order.
    var warnings: [AIIssue] { status.map { AIRules.warnings($0, settings: settings) } ?? [] }
}

/// Settings' Link AI row: its line, and whether something needs a look.
public struct LinkAIRowState: Sendable, Equatable {
    public var summary: String
    public var attention: Bool

    public init(status: AIStatus?, settings: AISettings?) {
        let row = AIRules.row(status: status, settings: settings)
        self.init(summary: row.summary, attention: row.attention)
    }

    public init(summary: String, attention: Bool = false) {
        self.summary = summary
        self.attention = attention
    }
}

public struct LinkAIScreen: View {
    var state: LinkAIUiState
    var onChange: (AIChange) -> Void
    var onSpam: (Bool) -> Void
    /// iOS's contact picker for one number; nil when cancelled. Only that number goes to Link.
    var onPickNumber: @MainActor () async -> String?
    var onRetryStatus: () -> Void

    @State private var typedNumber = ""
    @State private var inputError: String?
    @State private var costError: String?
    @State private var shortenTo: Int?
    @State private var editingBudget = false
    @State private var editingRate = false
    @State private var budgetText = ""
    @State private var rateText = ""

    public init(
        state: LinkAIUiState, onChange: @escaping (AIChange) -> Void = { _ in }, onSpam: @escaping (Bool) -> Void = { _ in },
        onPickNumber: @escaping @MainActor () async -> String? = { nil }, onRetryStatus: @escaping () -> Void = {}
    ) {
        self.state = state
        self.onChange = onChange
        self.onSpam = onSpam
        self.onPickNumber = onPickNumber
        self.onRetryStatus = onRetryStatus
    }

    public var body: some View {
        List {
            statusSection
            if let ai = state.settings {
                rulesSection(ai)
                quietSection(ai)
                knownSection(ai)
                retentionSection(ai)
                costSection(ai)
            } else {
                Section {
                    Text(AIRules.settingsUnavailable)
                        .font(.subheadline)
                        .foregroundStyle(LinkColor.onSurfaceVariant)
                }
                .listRowBackground(LinkColor.groupedRow)
            }
        }
        .listStyle(.insetGrouped)
        .linkGroupedList()
        .navigationTitle(AIRules.title)
        .navigationBarTitleDisplayMode(.inline)
        .tint(LinkColor.primary)
        .confirmationDialog(shortenTo.map(AIRules.shortenTitle) ?? "", isPresented: Binding(get: { shortenTo != nil }, set: { if !$0 { shortenTo = nil } }), titleVisibility: .visible) {
            if let d = shortenTo {
                Button(AIRules.shortenButton(d), role: .destructive) { onChange(.retentionDays(d)) }
            }
            Button("Cancel", role: .cancel) { shortenTo = nil }
        } message: {
            if let d = shortenTo { Text(AIRules.shortenMessage(d)) }
        }
        .alert(AIRules.budgetTitle, isPresented: $editingBudget) {
            TextField(AIRules.budgetPlaceholder, text: $budgetText)
                .keyboardType(.decimalPad)
            Button("Save") { submit(AIRules.budgetChange(budgetText), refused: AIRules.budgetInputRefused) }
            Button("Cancel", role: .cancel) {}
        } message: {
            Text(state.settings?.rateCentsPerMinute == 0 ? "\(AIRules.budgetHelp) \(AIRules.noRateHelp)" : AIRules.budgetHelp)
        }
        .alert(AIRules.rateTitle, isPresented: $editingRate) {
            TextField(AIRules.ratePlaceholder, text: $rateText)
                .keyboardType(.decimalPad)
            Button("Save") { submit(AIRules.rateChange(rateText), refused: AIRules.rateInputRefused) }
            Button("Cancel", role: .cancel) {}
        } message: {
            Text(state.settings.map(AIRules.budgetWithoutRate) == true ? "\(AIRules.rateHelp) \(AIRules.noRateHelp)" : AIRules.rateHelp)
        }
    }

    // MARK: Status

    @ViewBuilder private var statusSection: some View {
        Section {
            if let s = state.status {
                VStack(alignment: .leading, spacing: 4) {
                    Text(AIRules.month(s.month))
                        .font(.body)
                        .foregroundStyle(LinkColor.onSurface)
                    Text(AIRules.usageLine(s, rateCents: state.settings?.rateCentsPerMinute))
                        .font(.subheadline)
                        .foregroundStyle(LinkColor.onSurfaceVariant)
                    // Without a rate nothing counts towards the budget: no bar, the warning below.
                    if let ai = state.settings, ai.rateCentsPerMinute > 0,
                       let line = AIRules.budgetLine(estimatedCents: s.estimatedCents, budgetCents: ai.budgetCents),
                       let used = AIRules.budgetUsed(estimatedCents: s.estimatedCents, budgetCents: ai.budgetCents) {
                        ProgressView(value: min(1, used))
                            .tint(AIRules.budgetAlert(estimatedCents: s.estimatedCents, budgetCents: ai.budgetCents) ? LinkColor.warn : LinkColor.primary)
                            .padding(.top, 4)
                            .accessibilityLabel("Budget used")
                            .accessibilityValue(line)
                        Text(line)
                            .font(.footnote)
                            .foregroundStyle(LinkColor.onSurfaceVariant)
                    }
                }
                .accessibilityElement(children: .combine)
                .probe("ai usage")
                if state.warnings.isEmpty, !budgetWithoutRate {
                    Label(AIRules.allWell, systemImage: "checkmark.circle")
                        .font(.subheadline)
                        .foregroundStyle(LinkColor.onSurfaceVariant)
                }
            } else if state.statusNotFound {
                Text(AIRules.statusUnavailable)
                    .font(.subheadline)
                    .foregroundStyle(LinkColor.onSurfaceVariant)
            } else if state.statusFailed {
                VStack(alignment: .leading, spacing: 8) {
                    Text(AIRules.statusUnreachable)
                        .font(.subheadline)
                        .foregroundStyle(LinkColor.onSurfaceVariant)
                    Button("Try again", systemImage: "arrow.clockwise", action: onRetryStatus)
                        .font(.subheadline.weight(.medium))
                }
            } else {
                ProgressView().frame(maxWidth: .infinity).accessibilityLabel("Loading")
            }
        } header: {
            Text(AIRules.statusSection)
        }
        .listRowBackground(LinkColor.groupedRow)
        ForEach(state.warnings, id: \.self) { issue in
            Section {
                Banner(symbol: "exclamationmark.triangle.fill", title: AIRules.issueTitle(issue), text: AIRules.issueLine(issue))
                    .foregroundStyle(LinkColor.onWarnContainer)
            }
            .listRowBackground(LinkColor.warnContainer)
            .listSectionSpacing(8)
        }
        if budgetWithoutRate {
            Section {
                Banner(symbol: "exclamationmark.triangle.fill", title: AIRules.noRateTitle, text: AIRules.noRateLine)
                    .foregroundStyle(LinkColor.onWarnContainer)
                    .probe("budget without rate")
            }
            .listRowBackground(LinkColor.warnContainer)
            .listSectionSpacing(8)
        }
    }

    /// A budget is set but no rate: Link can't count towards it.
    private var budgetWithoutRate: Bool { state.settings.map(AIRules.budgetWithoutRate) == true }

    // MARK: Rules

    private func rulesSection(_ ai: AISettings) -> some View {
        Section {
            ForEach(AIRuleGroup.allCases, id: \.self) { group in
                let rule = Self.rule(ai, group)
                Picker(selection: Binding(get: { rule }, set: { onChange(.rule(group, $0)) })) {
                    ForEach(AIRule.choices, id: \.self) { r in
                        Text(AIRules.ruleTitle(r)).tag(r)
                    }
                    if rule == .unknown { Text(AIRules.ruleTitle(.unknown)).tag(AIRule.unknown) }
                } label: {
                    SettingsRow(symbol: Self.symbol(group), title: AIRules.groupTitle(group), subtitle: AIRules.ruleLine(rule))
                }
                .pickerStyle(.menu)
                .accessibilityLabel(AIRules.groupTitle(group))
                .accessibilityValue(AIRules.ruleTitle(rule))
            }
            .disabled(state.saving)
            if let spam = state.spamToAssistant {
                Toggle(isOn: Binding(get: { spam }, set: { onSpam($0) })) {
                    SettingsRow(symbol: "exclamationmark.shield", title: SpamRules.switchTitle, subtitle: SpamRules.switchLine)
                }
                .disabled(state.saving)
                .accessibilityValue(spam ? "On" : "Off")
            }
            if let error = state.error {
                Text(error)
                    .font(.subheadline)
                    .foregroundStyle(LinkColor.error)
                    .accessibilityLabel("Error: \(error)")
            }
        } header: {
            HStack {
                Text(AIRules.rulesSection)
                if state.sending {
                    Spacer()
                    ProgressView().controlSize(.small).accessibilityLabel("Saving")
                }
            }
        } footer: {
            Text(AIRules.rulesFooter)
        }
        .listRowBackground(LinkColor.groupedRow)
    }

    private func quietSection(_ ai: AISettings) -> some View {
        Section {
            Toggle(isOn: Binding(get: { ai.favouritesBreakQuiet }, set: { onChange(.favouritesBreakQuiet($0)) })) {
                SettingsRow(symbol: "moon", title: AIRules.quietTitle, subtitle: AIRules.quietLine(ai.favouritesBreakQuiet))
            }
            .disabled(state.saving)
            .accessibilityValue(ai.favouritesBreakQuiet ? "On" : "Off")
        } footer: {
            Text(AIRules.quietFooter)
        }
        .listRowBackground(LinkColor.groupedRow)
    }

    // MARK: Known numbers

    private func knownSection(_ ai: AISettings) -> some View {
        Section {
            if ai.knownNumbers.isEmpty {
                Text(AIRules.knownEmpty)
                    .font(.subheadline)
                    .foregroundStyle(LinkColor.onSurfaceVariant)
            }
            ForEach(ai.knownNumbers, id: \.self) { number in
                let favourite = state.favourites.contains(number)
                SettingsRow(
                    symbol: favourite ? "star.fill" : "person.crop.circle",
                    title: state.names[number] ?? PhoneFormat.format(PhoneFormat.toNational(number)),
                    subtitle: favourite ? AIRules.knownFavourite : (state.names[number] != nil ? PhoneFormat.format(PhoneFormat.toNational(number)) : nil)
                )
                .swipeActions(edge: .trailing) {
                    Button("Remove", systemImage: "minus.circle", role: .destructive) { onChange(.removeKnown(number)) }
                        .disabled(state.saving)
                }
                .contextMenu {
                    Button("Remove", systemImage: "minus.circle", role: .destructive) { onChange(.removeKnown(number)) }
                }
            }
            HStack(spacing: 10) {
                TextField(AIRules.addNumber, text: $typedNumber)
                    .keyboardType(.phonePad)
                    .textContentType(.telephoneNumber)
                    .onSubmit(addTyped)
                Button("Add", action: addTyped)
                    .buttonStyle(.bordered)
                    .buttonBorderShape(.capsule)
                    .disabled(typedNumber.allSatisfy(\.isWhitespace) || state.saving)
            }
            Button(AIRules.chooseContact, systemImage: "person.crop.circle.badge.plus") {
                Task { @MainActor in
                    if let picked = await onPickNumber() { add(picked, list: ai.knownNumbers) }
                }
            }
            .disabled(state.saving || ai.knownNumbers.count >= AIRules.maxKnownNumbers)
            if let inputError {
                Text(inputError)
                    .font(.subheadline)
                    .foregroundStyle(LinkColor.error)
                    .accessibilityLabel("Error: \(inputError)")
            }
        } header: {
            Text(AIRules.knownSection)
        } footer: {
            Text(AIRules.knownFooter)
        }
        .listRowBackground(LinkColor.groupedRow)
    }

    private func addTyped() {
        guard let list = state.settings?.knownNumbers else { return }
        if add(typedNumber, list: list) { typedNumber = "" }
    }

    @discardableResult
    private func add(_ raw: String, list: [String]) -> Bool {
        switch AIRules.add(raw, to: list) {
        case .failure(let refusal):
            inputError = refusal.message
            return false
        case .success(let change):
            inputError = nil
            onChange(change)
            return true
        }
    }

    // MARK: Retention and cost

    private func retentionSection(_ ai: AISettings) -> some View {
        Section {
            Picker(selection: Binding(get: { ai.retentionDays }, set: { d in
                if AIChange.retentionDays(d).shortensRetention(from: ai) { shortenTo = d } else { onChange(.retentionDays(d)) }
            })) {
                ForEach(AIRules.retentionChoices, id: \.self) { d in
                    Text(AIRules.days(d)).tag(d)
                }
                if !AIRules.retentionChoices.contains(ai.retentionDays) { Text(AIRules.days(ai.retentionDays)).tag(ai.retentionDays) }
            } label: {
                SettingsRow(symbol: "clock.arrow.circlepath", title: AIRules.retentionTitle)
            }
            .pickerStyle(.menu)
            .disabled(state.saving)
            .accessibilityLabel(AIRules.retentionTitle)
            .accessibilityValue(AIRules.days(ai.retentionDays))
        } header: {
            Text(AIRules.retentionSection)
        } footer: {
            Text(AIRules.retentionFooter)
        }
        .listRowBackground(LinkColor.groupedRow)
    }

    private func costSection(_ ai: AISettings) -> some View {
        Section {
            Button {
                budgetText = AIRules.editText(ai.budgetCents)
                editingBudget = true
            } label: {
                SettingsRow(symbol: "dollarsign.circle", title: AIRules.budgetTitle, subtitle: AIRules.budgetText(ai.budgetCents)) { chevron }
            }
            .buttonStyle(.plain)
            .disabled(state.saving)
            .accessibilityLabel(AIRules.budgetTitle)
            .accessibilityValue(AIRules.budgetText(ai.budgetCents))
            Button {
                rateText = AIRules.editText(ai.rateCentsPerMinute)
                editingRate = true
            } label: {
                SettingsRow(symbol: "gauge.with.dots.needle.33percent", title: AIRules.rateTitle, subtitle: AIRules.rateText(ai.rateCentsPerMinute)) { chevron }
            }
            .buttonStyle(.plain)
            .disabled(state.saving)
            .accessibilityLabel(AIRules.rateTitle)
            .accessibilityValue(AIRules.rateText(ai.rateCentsPerMinute))
            if let costError {
                Text(costError)
                    .font(.subheadline)
                    .foregroundStyle(LinkColor.error)
                    .accessibilityLabel("Error: \(costError)")
            }
        } header: {
            Text(AIRules.costSection)
        } footer: {
            Text(AIRules.costFooter)
        }
        .listRowBackground(LinkColor.groupedRow)
    }

    private var chevron: some View {
        Image(systemName: "chevron.right")
            .font(.footnote.weight(.semibold))
            .foregroundStyle(LinkColor.outline)
    }

    private func submit(_ result: Result<AIChange, SettingsRefusal>, refused: String) {
        switch result {
        case .success(let change):
            costError = nil
            onChange(change)
        case .failure:
            costError = refused
        }
    }

    // MARK: Plumbing

    static func rule(_ ai: AISettings, _ group: AIRuleGroup) -> AIRule {
        switch group {
        case .favourites: ai.favouritesRuleValue
        case .known: ai.knownRuleValue
        case .unknown: ai.unknownRuleValue
        }
    }

    static func symbol(_ group: AIRuleGroup) -> String {
        switch group {
        case .favourites: "star"
        case .known: "person.crop.circle.badge.checkmark"
        case .unknown: "person.crop.circle.badge.questionmark"
        }
    }
}
