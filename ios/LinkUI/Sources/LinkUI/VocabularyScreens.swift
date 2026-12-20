import LinkKit
import SwiftUI

/// Correct transcript: one line of the conversation, its text to change, and an optional
/// spelling to remember (a name or a few words, never the sentence). Save waits for Link's
/// answer; a refusal shows in the sheet, a change on another phone closes it.
public struct TranscriptEditSheet: View {
    var turn: TranscriptTurn
    var onSave: @MainActor (TranscriptEditRules.Edit) async -> TranscriptModel.EditOutcome

    @Environment(\.dismiss) private var dismiss
    @State private var text: String
    @State private var remember: Bool
    @State private var spelling: String
    /// The spelling was typed: no longer follows the suggestion.
    @State private var spellingTyped = false
    @State private var saving = false
    @State private var error: String?
    @FocusState private var focus: Field?

    enum Field { case text, spelling }

    /// `text`, `remember` and `spelling` start the sheet elsewhere than the turn as it is
    /// (screenshots and previews).
    public init(
        turn: TranscriptTurn, text: String? = nil, remember: Bool = false, spelling: String? = nil, error: String? = nil,
        onSave: @escaping @MainActor (TranscriptEditRules.Edit) async -> TranscriptModel.EditOutcome = { _ in .saved }
    ) {
        self.turn = turn
        self.onSave = onSave
        _text = State(initialValue: text ?? turn.text)
        _remember = State(initialValue: remember)
        _spelling = State(initialValue: spelling ?? "")
        _spellingTyped = State(initialValue: spelling != nil)
        _error = State(initialValue: error)
    }

    private var suggestion: String? { TranscriptEditRules.suggestedSpelling(original: turn.text, corrected: text) }

    public var body: some View {
        NavigationStack {
            Form {
                Section {
                    TextField(TranscriptEditRules.textLabel, text: $text, axis: .vertical)
                        .lineLimit(2...8)
                        .focused($focus, equals: .text)
                        .accessibilityLabel(TranscriptEditRules.textLabel)
                } header: {
                    Text("\(turn.name) · \(turn.time)")
                }
                .listRowBackground(LinkColor.groupedRow)

                Section {
                    Toggle(isOn: $remember.animation()) {
                        VStack(alignment: .leading, spacing: 2) {
                            Text(TranscriptEditRules.rememberSwitch)
                            Text(TranscriptEditRules.rememberLine)
                                .font(.footnote)
                                .foregroundStyle(LinkColor.onSurfaceVariant)
                                .fixedSize(horizontal: false, vertical: true)
                        }
                    }
                    if remember {
                        TextField(TranscriptEditRules.rememberLabel, text: $spelling)
                            .textInputAutocapitalization(.words)
                            .autocorrectionDisabled()
                            .submitLabel(.done)
                            .focused($focus, equals: .spelling)
                            .accessibilityLabel(TranscriptEditRules.rememberLabel)
                            .onChange(of: spelling) { _, now in
                                if focus == .spelling, now != suggestion { spellingTyped = true }
                            }
                    }
                } footer: {
                    Text(TranscriptEditRules.editedNote)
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
            .navigationTitle(TranscriptEditRules.sheetTitle)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(TranscriptEditRules.cancel) { dismiss() }
                        .disabled(saving)
                }
                ToolbarItem(placement: .confirmationAction) {
                    if saving {
                        ProgressView().accessibilityLabel("Saving")
                    } else {
                        Button(TranscriptEditRules.save, action: save)
                            .fontWeight(.semibold)
                    }
                }
            }
            .interactiveDismissDisabled(saving)
            .onChange(of: text) { _, _ in follow() }
            .onChange(of: remember) { _, on in
                if on {
                    follow()
                    focus = .spelling
                }
            }
        }
        .tint(LinkColor.primary)
        .presentationDetents([.medium, .large])
    }

    /// The spelling follows the changed words until it is typed.
    private func follow() {
        guard remember, !spellingTyped else { return }
        spelling = suggestion ?? spelling
    }

    private func save() {
        switch TranscriptEditRules.edit(index: turn.id, original: turn.text, typed: text, remember: remember ? spelling : nil) {
        case .failure(let refusal):
            withAnimation { error = refusal.message }
        case .success(let edit):
            error = nil
            saving = true
            Task { @MainActor in
                let outcome = await onSave(edit)
                saving = false
                switch outcome {
                case .saved, .changed: dismiss()
                case .failed(let message): withAnimation { error = message }
                }
            }
        }
    }
}

/// Settings › Transcripts › Vocabulary as Link has it, with the change on its way made on it.
public struct VocabularyUiState: Sendable, Equatable, CustomStringConvertible {
    /// As shown: alphabetically.
    public var terms: [String]
    /// Link has answered and a change can be sent.
    public var editable: Bool
    public var loading: Bool
    public var saving: Bool
    public var offline: Bool
    public var notFound: Bool
    public var error: String?

    public init(
        terms: [String] = [], editable: Bool = true, loading: Bool = false, saving: Bool = false, offline: Bool = false, notFound: Bool = false,
        error: String? = nil
    ) {
        self.terms = VocabularyRules.sorted(terms)
        self.editable = editable
        self.loading = loading
        self.saving = saving
        self.offline = offline
        self.notFound = notFound
        self.error = error
    }

    /// Never the terms.
    public var description: String { "VocabularyUiState(\(terms.count) terms, editable: \(editable))" }

    /// Nothing to show yet: the first read is on its way.
    var firstLoad: Bool { loading && terms.isEmpty && !editable }
}

/// The vocabulary: add a name or word at the top, the list below with swipe (or VoiceOver's
/// action) to remove, and what it is for. Every change goes to Link at once.
public struct VocabularyScreen: View {
    var state: VocabularyUiState
    /// Checks and sends an add: why it can't be made, or nil.
    var onAdd: (String) -> String?
    var onRemove: (String) -> Void
    var onRetry: () -> Void

    @State private var draft: String
    @State private var refusal: String?
    @FocusState private var adding: Bool

    public init(
        state: VocabularyUiState, draft: String = "", onAdd: @escaping (String) -> String? = { _ in nil }, onRemove: @escaping (String) -> Void = { _ in },
        onRetry: @escaping () -> Void = {}
    ) {
        self.state = state
        self.onAdd = onAdd
        self.onRemove = onRemove
        self.onRetry = onRetry
        _draft = State(initialValue: draft)
    }

    public var body: some View {
        List {
            if state.notFound {
                Section {
                    Banner(symbol: "exclamationmark.circle", text: VocabularyRules.notFound)
                        .foregroundStyle(LinkColor.onSurfaceVariant)
                }
                .listRowBackground(LinkColor.groupedRow)
            } else if state.firstLoad {
                Section {
                    HStack {
                        Spacer()
                        ProgressView().accessibilityLabel("Loading the vocabulary")
                        Spacer()
                    }
                    .padding(.vertical, 12)
                }
                .listRowBackground(LinkColor.groupedRow)
            } else if state.offline && !state.editable && state.terms.isEmpty {
                Section {
                    VStack(spacing: 12) {
                        Banner(symbol: "icloud.slash", text: VocabularyRules.unreachable)
                        Button(TranscriptRules.tryAgain, systemImage: "arrow.clockwise", action: onRetry)
                            .buttonStyle(.bordered)
                            .buttonBorderShape(.capsule)
                    }
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 8)
                }
                .listRowBackground(LinkColor.groupedRow)
            } else {
                addSection
                termsSection
            }
        }
        .listStyle(.insetGrouped)
        .linkGroupedList()
        .navigationTitle(VocabularyRules.title)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            if state.saving {
                ToolbarItem(placement: .topBarTrailing) {
                    ProgressView().accessibilityLabel("Saving")
                }
            }
        }
        .tint(LinkColor.primary)
    }

    private var addSection: some View {
        Section {
            HStack(spacing: 12) {
                Image(systemName: "character.book.closed")
                    .foregroundStyle(LinkColor.onSurfaceVariant)
                    .frame(width: 28)
                    .accessibilityHidden(true)
                TextField(VocabularyRules.addPlaceholder, text: $draft)
                    .textInputAutocapitalization(.words)
                    .autocorrectionDisabled()
                    .submitLabel(.done)
                    .focused($adding)
                    .onSubmit(add)
                    .onChange(of: draft) { _, _ in refusal = nil }
                    .accessibilityLabel(VocabularyRules.addPlaceholder)
                Button(VocabularyRules.add, action: add)
                    .buttonStyle(.bordered)
                    .buttonBorderShape(.capsule)
                    .disabled(!state.editable || VocabularyRules.clean(draft).isEmpty)
            }
            if let message = refusal ?? state.error {
                Text(message)
                    .font(.subheadline)
                    .foregroundStyle(LinkColor.error)
                    .accessibilityLabel("Error: \(message)")
            }
        } header: {
            Text(VocabularyRules.lead)
                .font(.subheadline)
                .textCase(nil)
                .foregroundStyle(LinkColor.onSurfaceVariant)
                .padding(.bottom, 6)
        }
        .listRowBackground(LinkColor.groupedRow)
    }

    private var termsSection: some View {
        Section {
            if state.terms.isEmpty {
                VStack(alignment: .leading, spacing: 2) {
                    Text(VocabularyRules.none)
                        .foregroundStyle(LinkColor.onSurface)
                    Text(VocabularyRules.noneLine)
                        .font(.subheadline)
                        .foregroundStyle(LinkColor.onSurfaceVariant)
                }
                .padding(.vertical, 4)
                .accessibilityElement(children: .combine)
            }
            ForEach(state.terms, id: \.self) { term in
                Text(term)
                    .foregroundStyle(LinkColor.onSurface)
                    .swipeActions(edge: .trailing) {
                        if state.editable {
                            Button(VocabularyRules.remove, systemImage: "trash", role: .destructive) { onRemove(term) }
                        }
                    }
                    .accessibilityActions {
                        if state.editable {
                            Button(VocabularyRules.remove) { onRemove(term) }
                        }
                    }
            }
        } header: {
            if !state.terms.isEmpty { Text(VocabularyRules.count(state.terms.count)) }
        } footer: {
            Text(VocabularyRules.footer)
        }
        .listRowBackground(LinkColor.groupedRow)
    }

    private func add() {
        let refused = onAdd(draft)
        withAnimation { refusal = refused }
        if refused == nil {
            draft = ""
            adding = true
        }
    }
}
