import Foundation
import LinkKit
import SwiftUI

/// What saving a reminder or an event came to.
public enum FollowUpSaveResult: Sendable, Equatable {
    case saved
    /// iOS says Link may not add to Reminders or Calendar.
    case denied
    case failed
}

/// The call's detail's Follow up: who the call was with and the number to call back on, when
/// there is one Link can call.
public struct FollowUpUiState: Sendable, Equatable {
    /// The contact's name or the number, as the detail's title.
    public var caller: String
    /// The number Call back dials (after asking) and where it came from
    /// (`FollowUpRules.suggestedCallBack`): the call's one suggestion, for Follow up's Call back and
    /// the assistant's message's alike, with or without a summary; nil hides both.
    public var callBack: FollowUpRules.CallBack?
    /// "Today, 21:04": when the call was, for the notes.
    public var when: String?

    public init(caller: String, callBack: FollowUpRules.CallBack? = nil, when: String? = nil) {
        self.caller = caller
        self.callBack = callBack
        self.when = when
    }
}

/// A reminder or a calendar event from a call's summary: filled in, every field editable, and
/// added only with Add. the owner picks Reminder or Calendar event at the top. The date is the
/// summary's only when it states one clearly; otherwise the sheet says why. The summary goes
/// into the notes only when the owner switches it on for this draft.
public struct FollowUpSheet: View {
    var onSave: @MainActor (FollowUpRules.Draft) async -> FollowUpSaveResult

    @Environment(\.dismiss) private var dismiss
    /// The date pickers' zone: a time they show twice is refused on Add.
    @Environment(\.timeZone) private var zone
    @State private var draft: FollowUpRules.Draft
    @State private var saving = false
    @State private var error: String?
    /// the owner changed the date: what the summary said about it no longer applies.
    @State private var dateChanged = false

    /// `dateChanged`: the owner has set the date himself already (the summary's line no longer shows).
    public init(
        draft: FollowUpRules.Draft, error: String? = nil, dateChanged: Bool = false,
        onSave: @escaping @MainActor (FollowUpRules.Draft) async -> FollowUpSaveResult = { _ in .saved }
    ) {
        self.onSave = onSave
        _draft = State(initialValue: draft)
        _error = State(initialValue: error)
        _dateChanged = State(initialValue: dateChanged)
    }

    public var body: some View {
        NavigationStack {
            Form {
                Section {
                    Picker("Add as", selection: $draft.kind) {
                        ForEach(FollowUpRules.Kind.allCases) { k in
                            Text(FollowUpRules.kindTitle(k)).tag(k)
                        }
                    }
                    .pickerStyle(.segmented)
                    .labelsHidden()
                    .listRowBackground(Color.clear)
                    .listRowInsets(EdgeInsets())
                }

                Section {
                    TextField(FollowUpRules.titleLabel, text: $draft.title, axis: .vertical)
                        .lineLimit(1...3)
                        .accessibilityLabel(FollowUpRules.titleLabel)
                    DatePicker(
                        draft.kind == .reminder ? FollowUpRules.dueLabel : FollowUpRules.startsLabel,
                        selection: $draft.start
                    )
                    if draft.kind == .event {
                        DatePicker(FollowUpRules.endsLabel, selection: $draft.end, in: draft.start...)
                    }
                } footer: {
                    if !dateChanged, !isDoubt {
                        Text(FollowUpRules.suggestionLine(draft.suggestion))
                    }
                }
                .listRowBackground(LinkColor.groupedRow)

                if !dateChanged, case .doubt(let doubt) = draft.suggestion {
                    Section {
                        Banner(
                            symbol: "exclamationmark.triangle.fill", title: FollowUpRules.doubtTitle,
                            text: FollowUpRules.suggestionLine(.doubt(doubt))
                        )
                        .foregroundStyle(LinkColor.onWarnContainer)
                        .probe("date doubt")
                    }
                    .listRowBackground(LinkColor.warnContainer)
                    .listSectionSpacing(8)
                }

                Section {
                    TextField(FollowUpRules.notesLabel, text: $draft.notes, axis: .vertical)
                        .lineLimit(2...10)
                        .accessibilityLabel(FollowUpRules.notesLabel)
                    if !draft.summary.isEmpty {
                        Toggle(isOn: $draft.includeSummary) {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(FollowUpRules.includeSummary)
                                    .foregroundStyle(LinkColor.onSurface)
                                Text(FollowUpRules.includeSummaryLine(draft.includeSummary))
                                    .font(.footnote)
                                    .foregroundStyle(LinkColor.onSurfaceVariant)
                            }
                        }
                        .accessibilityValue(draft.includeSummary ? "On" : "Off")
                        .probe("include summary")
                        if draft.includeSummary {
                            Text(draft.summary)
                                .font(.subheadline)
                                .foregroundStyle(LinkColor.onSurfaceVariant)
                                .fixedSize(horizontal: false, vertical: true)
                                .accessibilityLabel("Summary to add: \(draft.summary)")
                        }
                    }
                } header: {
                    Text(FollowUpRules.notesLabel)
                } footer: {
                    Text(FollowUpRules.whereLine(draft.kind, includeSummary: draft.includeSummary))
                }
                .listRowBackground(LinkColor.groupedRow)

                if let error {
                    Section {
                        Label(error, systemImage: "exclamationmark.circle")
                            .font(.subheadline)
                            .foregroundStyle(LinkColor.error)
                            .accessibilityLabel("Error: \(error)")
                    }
                    .listRowBackground(LinkColor.groupedRow)
                }
            }
            .linkGroupedList()
            .navigationTitle(FollowUpRules.sheetTitle(draft.kind))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") { dismiss() }
                        .disabled(saving)
                }
                ToolbarItem(placement: .confirmationAction) {
                    if saving {
                        ProgressView().accessibilityLabel("Adding")
                    } else {
                        Button("Add", action: save)
                            .fontWeight(.semibold)
                            .accessibilityLabel(FollowUpRules.addButton(draft.kind))
                    }
                }
            }
            .interactiveDismissDisabled(saving)
            .onChange(of: draft.start) { old, new in
                // The event keeps its length when its start moves.
                draft.end = new.addingTimeInterval(max(60, draft.end.timeIntervalSince(old)))
                dateChanged = true
            }
            .onChange(of: draft.kind) { error = nil }
        }
        .tint(LinkColor.primary)
        .presentationDetents([.large])
    }

    private var isDoubt: Bool {
        if case .doubt = draft.suggestion { return true }
        return false
    }

    private func save() {
        if let refusal = FollowUpRules.check(draft, zone: zone) {
            withAnimation { error = refusal }
            return
        }
        error = nil
        saving = true
        let kind = draft.kind
        Task { @MainActor in
            let result = await onSave(draft)
            saving = false
            switch result {
            case .saved: dismiss()
            case .denied: withAnimation { error = FollowUpRules.denied(kind) }
            case .failed: withAnimation { error = FollowUpRules.saveFailed }
            }
        }
    }
}
