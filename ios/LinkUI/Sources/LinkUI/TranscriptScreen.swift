import LinkKit
import SwiftUI

/// What the call's detail shows: plain values from `TranscriptModel` and the call's history
/// entry. Never logged: the summary and the turns are private.
public struct TranscriptUiState: Sendable, Equatable, CustomStringConvertible {
    /// The contact's name or the number, as Recents shows it.
    public var title: String
    /// "Today, 21:04 · talked 3 min"; nil when the call is no longer in Recents.
    public var subtitle: String?
    public var phase: TranscriptModel.Phase
    public var summary: String?
    public var turns: [TranscriptTurn]
    /// A read is on its way while something already shows.
    public var refreshing: Bool
    /// A call the assistant answered: what came of it and its message, shown first (contract 4.16).
    public var assistant: AssistantDetail?
    /// Link takes corrections of this transcript's segments (`editable`).
    public var editable: Bool
    /// A new summary is being made after a correction (`summary_pending`).
    public var summaryUpdating: Bool
    /// A correction or a regenerate is on its way.
    public var saving: Bool
    /// The contact's name to offer for the vocabulary: only when the owner taps Add is it sent, and
    /// nil when it is there already (or the other party isn't a contact).
    public var callerSpelling: String?
    /// Follow up under the summary: Call back, Reminder, Calendar; nil hides it.
    public var followUp: FollowUpUiState?

    public init(
        title: String, subtitle: String? = nil, phase: TranscriptModel.Phase = .loading, summary: String? = nil, turns: [TranscriptTurn] = [],
        refreshing: Bool = false, assistant: AssistantDetail? = nil, editable: Bool = false, summaryUpdating: Bool = false,
        saving: Bool = false, callerSpelling: String? = nil, followUp: FollowUpUiState? = nil
    ) {
        self.title = title
        self.subtitle = subtitle
        self.phase = phase
        self.summary = summary
        self.turns = turns
        self.refreshing = refreshing
        self.assistant = assistant
        self.editable = editable
        self.summaryUpdating = summaryUpdating
        self.saving = saving
        self.callerSpelling = callerSpelling
        self.followUp = followUp
    }

    /// Never the summary, the text or the message.
    public var description: String {
        "TranscriptUiState(\(phase), \(turns.count) turns, assistant: \(assistant != nil), editable: \(editable), updating: \(summaryUpdating))"
    }

    /// What Share sends: who and when, then the summary.
    var shareText: String? {
        summary.map { TranscriptRules.shareText(title: title, when: subtitle, summary: $0) }
    }

    /// The summary card shows: a summary, pending refresh or the option to try again.
    var showsSummary: Bool { summary != nil || summaryUpdating || editable }
}

/// The call's detail (docs/transcripts.md, "In the apps"): the assistant's message first when it
/// answered (docs/receptionist.md), then the summary, with Copy and Share, then the conversation, the owner's turns on the right and the other party's on the left,
/// each with its time from the start of the call. Pending, failed, not found and no answer
/// each say so.
public struct TranscriptScreen: View {
    var state: TranscriptUiState
    var onRetry: () -> Void
    var onCopy: (String) -> Void
    /// Call back, once the owner confirms it: the suggested number (E.164), dialled like a typed one.
    var onCallBack: (String) -> Void
    /// A segment's correction, checked: Link's answer, or why not.
    var onEdit: @MainActor (TranscriptEditRules.Edit) async -> TranscriptModel.EditOutcome
    /// Regenerate summary.
    var onRegenerate: @MainActor () async -> TranscriptModel.EditOutcome
    /// The contact's name added to the vocabulary: nil once saved, else why not.
    var onAddSpelling: @MainActor (String) async -> String?
    /// Follow up's reminder or event, as the owner added it in its sheet.
    var onFollowUp: @MainActor (FollowUpRules.Draft) async -> FollowUpSaveResult

    @Environment(\.foldSplit) private var split
    @State private var copied = false
    /// The turn being corrected.
    @State private var editing: TranscriptTurn?
    /// What the last regenerate or a correction that couldn't be made says.
    @State private var notice: String?
    @State private var addingSpelling = false
    @State private var spellingError: String?
    @State private var spellingAdded = false
    @State private var spellingDismissed = false
    /// The call back being confirmed: every Call back asks first, naming the number and where it
    /// came from.
    @State private var confirming: FollowUpRules.CallBack?
    /// Follow up's sheet, filled in from the summary.
    @State private var followUpDraft: FollowUpRules.Draft?
    /// "Added to Reminders" after the sheet's Add.
    @State private var followUpAdded: String?

    public init(
        state: TranscriptUiState, onRetry: @escaping () -> Void = {}, onCopy: @escaping (String) -> Void = { _ in },
        onCallBack: @escaping (String) -> Void = { _ in },
        onEdit: @escaping @MainActor (TranscriptEditRules.Edit) async -> TranscriptModel.EditOutcome = { _ in .saved },
        onRegenerate: @escaping @MainActor () async -> TranscriptModel.EditOutcome = { .saved },
        onAddSpelling: @escaping @MainActor (String) async -> String? = { _ in nil },
        onFollowUp: @escaping @MainActor (FollowUpRules.Draft) async -> FollowUpSaveResult = { _ in .saved }
    ) {
        self.state = state
        self.onRetry = onRetry
        self.onCopy = onCopy
        self.onCallBack = onCallBack
        self.onEdit = onEdit
        self.onRegenerate = onRegenerate
        self.onAddSpelling = onAddSpelling
        self.onFollowUp = onFollowUp
    }

    public var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 0) {
                header
                // Whatever the transcript's state, the assistant's message shows first.
                if let assistant = state.assistant {
                    assistantCard(assistant)
                        .padding(.horizontal, 16)
                        .padding(.bottom, state.phase == .ready && state.showsSummary ? 12 : 0)
                }
                content
            }
            .padding(.bottom, 24)
        }
        .scrollBounceBehavior(.basedOnSize)
        .background(LinkColor.groupedBackground)
        .navigationTitle(TranscriptRules.title)
        .navigationBarTitleDisplayMode(.inline)
        .tint(LinkColor.primary)
        .sheet(item: $editing) { turn in
            TranscriptEditSheet(turn: turn) { edit in
                let outcome = await onEdit(edit)
                if case .changed(let message) = outcome { notice = message }
                return outcome
            }
        }
        .onChange(of: state.editable) { _, editable in
            if !editable { editing = nil }
        }
        .sheet(item: $followUpDraft) { draft in
            FollowUpSheet(draft: draft) { d in
                let result = await onFollowUp(d)
                if result == .saved { withAnimation { followUpAdded = FollowUpRules.added(d.kind) } }
                return result
            }
        }
        .confirmationDialog(
            confirming.map { FollowUpRules.callBackTitle($0, caller: state.followUp?.caller ?? state.title) } ?? "",
            isPresented: Binding(get: { confirming != nil }, set: { if !$0 { confirming = nil } }),
            titleVisibility: .visible, presenting: confirming
        ) { c in
            Button(FollowUpRules.callBackConfirm) { onCallBack(c.number) }
            Button("Cancel", role: .cancel) {}
        } message: { c in
            Text(FollowUpRules.callBackMessage(c))
        }
    }

    private var header: some View {
        VStack(alignment: .leading, spacing: 2) {
            Text(state.title)
                .font(.title2.weight(.semibold))
                .foregroundStyle(LinkColor.onSurface)
                .lineLimit(1)
                .accessibilityAddTraits(.isHeader)
            if let subtitle = state.subtitle {
                Text(subtitle)
                    .font(.subheadline)
                    .foregroundStyle(LinkColor.onSurfaceVariant)
                    .lineLimit(1)
            }
            if state.refreshing {
                ProgressView()
                    .progressViewStyle(.linear)
                    .padding(.top, 6)
                    .accessibilityLabel("Loading")
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(.horizontal, 20)
        .padding(.top, 12)
        .padding(.bottom, 12)
    }

    @ViewBuilder private var content: some View {
        switch state.phase {
        case .ready:
            conversation
        case .closed, .loading:
            ProgressView()
                .controlSize(.large)
                .frame(maxWidth: .infinity, minHeight: 280)
                .accessibilityLabel("Loading the transcript")
        case .pending:
            message(symbol: "hourglass", title: TranscriptRules.pending, line: TranscriptRules.pendingLine)
        case .failed:
            message(symbol: "text.badge.xmark", title: TranscriptRules.failed, line: TranscriptRules.failedLine)
        case .notFound:
            message(symbol: "text.badge.xmark", title: TranscriptRules.notFound, line: TranscriptRules.notFoundLine)
        case .unreachable, .paused:
            let paused = state.phase == .paused
            VStack(spacing: 12) {
                message(symbol: paused ? "pause.circle" : "icloud.slash", title: paused ? TranscriptRules.paused : TranscriptRules.cantReach, line: nil)
                Button(TranscriptRules.tryAgain, systemImage: "arrow.clockwise", action: onRetry)
                    .buttonStyle(.bordered)
                    .buttonBorderShape(.capsule)
            }
            .frame(maxWidth: .infinity)
        }
    }

    private func message(symbol: String, title: String, line: String?) -> some View {
        ContentUnavailableView {
            Label(title, systemImage: symbol)
        } description: {
            if let line { Text(line) }
        }
        .foregroundStyle(LinkColor.onSurfaceVariant)
        .frame(maxWidth: .infinity, minHeight: 280)
    }

    private var conversation: some View {
        VStack(alignment: .leading, spacing: 0) {
            if state.showsSummary {
                summaryCard
                    .padding(.horizontal, 16)
            }
            if state.editable, let name = state.callerSpelling, !spellingDismissed {
                callerSpellingCard(name)
                    .padding(.horizontal, 16)
                    .padding(.top, state.showsSummary ? 12 : 0)
            } else if spellingAdded {
                Label(TranscriptEditRules.addedCaller, systemImage: "checkmark.circle.fill")
                    .font(.footnote)
                    .foregroundStyle(LinkColor.onSurfaceVariant)
                    .padding(.horizontal, 20)
                    .padding(.top, 10)
            }
            if let notice {
                ToneCard(tone: .warn, padding: 12) {
                    Banner(symbol: "exclamationmark.circle", text: notice)
                }
                .padding(.horizontal, 16)
                    .padding(.top, 12)
            }
            Text(TranscriptRules.conversation)
                .font(.footnote.weight(.semibold))
                .textCase(.uppercase)
                .foregroundStyle(LinkColor.onSurfaceVariant)
                .padding(.horizontal, 20)
                .padding(.top, 22)
                .padding(.bottom, state.editable && !state.turns.isEmpty ? 0 : 4)
                .accessibilityAddTraits(.isHeader)
            if state.editable && !state.turns.isEmpty {
                Text(TranscriptEditRules.tapToCorrect)
                    .font(.footnote)
                    .foregroundStyle(LinkColor.onSurfaceVariant)
                    .padding(.horizontal, 20)
                    .padding(.bottom, 4)
            }
            if state.turns.isEmpty {
                Text(TranscriptRules.noSpeech)
                    .font(.subheadline)
                    .foregroundStyle(LinkColor.onSurfaceVariant)
                    .padding(.horizontal, 20)
                    .padding(.vertical, 8)
            }
            ForEach(state.turns) { turn in
                // A name only where the speaker changes, as in a chat.
                let first = turn.id == 0 || state.turns[turn.id - 1].who != turn.who
                if state.editable {
                    Button { open(turn) } label: {
                        TurnView(turn: turn, showName: first, wide: split, selectable: false)
                    }
                    .buttonStyle(.plain)
                    .disabled(state.saving)
                    .accessibilityHint(TranscriptEditRules.correctHint)
                    .contextMenu {
                        Button(TranscriptEditRules.correct, systemImage: "pencil") { open(turn) }
                        Button(TranscriptRules.copy, systemImage: "doc.on.doc") { onCopy(turn.text) }
                    }
                } else {
                    TurnView(turn: turn, showName: first, wide: split)
                }
            }
        }
    }

    /// What the assistant did on the call: the message (who, what about, the number to call
    /// back with a button, urgent) or what came of it instead. A message's Call back offers the
    /// call's one suggestion, as Follow up does, with or without a summary; when that is the number
    /// the call came from instead of the message's, the button names it and says so. Both ask first.
    private func assistantCard(_ a: AssistantDetail) -> some View {
        ToneCard(tone: .high, padding: 0) {
            VStack(alignment: .leading, spacing: 10) {
                HStack(spacing: 8) {
                    Label(a.title, systemImage: CallSymbol.assistant)
                        .font(.subheadline.weight(.semibold))
                        .accessibilityAddTraits(.isHeader)
                    Spacer(minLength: 0)
                    if a.urgent {
                        Text(ReceptionistRules.urgentMark)
                            .font(.footnote.weight(.semibold))
                            .foregroundStyle(LinkColor.onError)
                            .padding(.horizontal, 8)
                            .padding(.vertical, 2)
                            .background(LinkColor.error, in: Capsule())
                    }
                }
                if let name = a.name { messageField(ReceptionistRules.name, name) }
                if let reason = a.reason { messageField(ReceptionistRules.reason, reason) }
                if let display = a.callbackDisplay { messageField(ReceptionistRules.callBackOn, display, note: a.callbackRefused) }
                if a.message, let c = state.followUp?.callBack {
                    let fallsBack = FollowUpRules.fallsBack(message: a.callbackNumber, callBack: c)
                    VStack(alignment: .leading, spacing: 6) {
                        Button(fallsBack ? FollowUpRules.fallbackButton(c) : ReceptionistRules.callBack, systemImage: "phone.fill") { confirming = c }
                            .buttonStyle(.bordered)
                            .buttonBorderShape(.capsule)
                            .font(.subheadline.weight(.medium))
                        if fallsBack {
                            Text(FollowUpRules.fallbackNote)
                                .font(.footnote)
                                .foregroundStyle(LinkColor.onSurfaceVariant)
                                .fixedSize(horizontal: false, vertical: true)
                        }
                    }
                    .padding(.top, 2)
                    .probe("message call back")
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.horizontal, 16)
            .padding(.vertical, 14)
        }
    }

    /// A message's field; `note` under it says why Link won't call a number.
    private func messageField(_ label: String, _ value: String, note: String? = nil) -> some View {
        VStack(alignment: .leading, spacing: 2) {
            Text(label)
                .font(.caption)
                .foregroundStyle(LinkColor.onSurfaceVariant)
            Text(value)
                .font(.body)
                .textSelection(.enabled)
                .fixedSize(horizontal: false, vertical: true)
            if let note {
                Text(note)
                    .font(.footnote)
                    .foregroundStyle(LinkColor.onSurfaceVariant)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
        .accessibilityElement(children: .combine)
    }

    private func open(_ turn: TranscriptTurn) {
        notice = nil
        editing = turn
    }

    /// The summary with Copy and Share; while a new one is made, a line saying so instead of
    /// its buttons. Regenerate summary while the transcript takes corrections.
    private var summaryCard: some View {
        ToneCard(tone: .high, padding: 0) {
            VStack(alignment: .leading, spacing: 8) {
                Label(TranscriptRules.summary, systemImage: "text.alignleft")
                    .font(.subheadline.weight(.semibold))
                    .accessibilityAddTraits(.isHeader)
                if let summary = state.summary {
                    Text(summary)
                        .font(.body)
                        .foregroundStyle(state.summaryUpdating ? LinkColor.onSurfaceVariant : LinkColor.onSurface)
                        .textSelection(.enabled)
                        .fixedSize(horizontal: false, vertical: true)
                }
                if state.summaryUpdating {
                    HStack(alignment: .firstTextBaseline, spacing: 10) {
                        ProgressView()
                            .controlSize(.small)
                            .accessibilityHidden(true)
                        VStack(alignment: .leading, spacing: 2) {
                            Text(TranscriptEditRules.updating)
                                .font(.subheadline.weight(.medium))
                            Text(TranscriptEditRules.updatingLine)
                                .font(.footnote)
                                .foregroundStyle(LinkColor.onSurfaceVariant)
                                .fixedSize(horizontal: false, vertical: true)
                        }
                    }
                    .padding(.top, 2)
                    .accessibilityElement(children: .combine)
                } else {
                    summaryActions
                    if let followUp = state.followUp, let summary = state.summary {
                        followUpActions(followUp, summary: summary)
                    }
                }
            }
            .padding(.horizontal, 16)
            .padding(.top, 14)
            .padding(.bottom, 12)
        }
        .animation(.default, value: state.summaryUpdating)
    }

    /// Follow up: Call back (asks first), and a reminder or calendar event filled in from the
    /// summary, opened in a sheet to change and add. Nothing is sent or saved by itself.
    private func followUpActions(_ f: FollowUpUiState, summary: String) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            Divider()
            Text(FollowUpRules.section)
                .font(.footnote.weight(.semibold))
                .foregroundStyle(LinkColor.onSurfaceVariant)
                .accessibilityAddTraits(.isHeader)
            ViewThatFits(in: .horizontal) {
                HStack(spacing: 8) { followUpButtons(f, summary: summary) }
                VStack(alignment: .leading, spacing: 8) { followUpButtons(f, summary: summary) }
            }
            .font(.subheadline.weight(.medium))
            if let c = f.callBack {
                Text(FollowUpRules.callBackLine(c))
                    .font(.footnote)
                    .foregroundStyle(LinkColor.onSurfaceVariant)
                    .fixedSize(horizontal: false, vertical: true)
                    .probe("call back number")
            }
            if let followUpAdded {
                Label(followUpAdded, systemImage: "checkmark.circle.fill")
                    .font(.footnote)
                    .foregroundStyle(LinkColor.onSurfaceVariant)
                    .transition(.opacity)
            }
        }
        .padding(.top, 6)
        .probe("follow up")
    }

    @ViewBuilder private func followUpButtons(_ f: FollowUpUiState, summary: String) -> some View {
        if let c = f.callBack {
            Button(FollowUpRules.callBack, systemImage: "phone") { confirming = c }
                .buttonStyle(.bordered)
                .buttonBorderShape(.capsule)
        }
        Button(FollowUpRules.reminder, systemImage: "checklist") { openFollowUp(.reminder, f, summary: summary) }
            .buttonStyle(.bordered)
            .buttonBorderShape(.capsule)
        Button(FollowUpRules.event, systemImage: "calendar.badge.plus") { openFollowUp(.event, f, summary: summary) }
            .buttonStyle(.bordered)
            .buttonBorderShape(.capsule)
    }

    private func openFollowUp(_ kind: FollowUpRules.Kind, _ f: FollowUpUiState, summary: String) {
        followUpAdded = nil
        followUpDraft = FollowUpRules.draft(kind, caller: f.caller, summary: summary, when: f.when, now: Date(), zone: .current)
    }

    private var summaryActions: some View {
        ViewThatFits(in: .horizontal) {
            HStack(spacing: 4) {
                regenerateButton
                Spacer(minLength: 0)
                copyShare
            }
            VStack(alignment: .trailing, spacing: 8) {
                HStack(spacing: 4) {
                    Spacer(minLength: 0)
                    copyShare
                }
                regenerateButton
            }
        }
        .font(.subheadline.weight(.medium))
        .padding(.top, 4)
    }

    @ViewBuilder private var regenerateButton: some View {
        if state.editable {
            Button(TranscriptEditRules.regenerate, systemImage: "arrow.triangle.2.circlepath") {
                notice = nil
                Task { @MainActor in
                    switch await onRegenerate() {
                    case .saved: break
                    case .failed(let message), .changed(let message): notice = message
                    }
                }
            }
            .buttonStyle(.borderless)
            .disabled(state.saving)
            .accessibilityHint(TranscriptEditRules.regenerateHint)
        }
    }

    @ViewBuilder private var copyShare: some View {
        if let summary = state.summary {
            if copied {
                Text(TranscriptRules.copied)
                    .font(.footnote)
                    .foregroundStyle(LinkColor.onSurfaceVariant)
                    .transition(.opacity)
            }
            Button(TranscriptRules.copy, systemImage: "doc.on.doc") {
                onCopy(summary)
                withAnimation { copied = true }
            }
            .buttonStyle(.borderless)
            if let text = state.shareText {
                ShareLink(item: text) {
                    Label(TranscriptRules.share, systemImage: "square.and.arrow.up")
                }
                .buttonStyle(.borderless)
                .padding(.leading, 12)
            }
        }
    }

    /// The opt-in offer to spell the contact's name this way: only the name goes to Link, and
    /// only when the owner taps Add.
    private func callerSpellingCard(_ name: String) -> some View {
        ToneCard(tone: .outline, padding: 0) {
            VStack(alignment: .leading, spacing: 6) {
                Label(TranscriptEditRules.addCallerTitle(name), systemImage: "character.book.closed")
                    .font(.subheadline.weight(.semibold))
                    .foregroundStyle(LinkColor.onSurface)
                Text(TranscriptEditRules.addCallerLine)
                    .font(.footnote)
                    .foregroundStyle(LinkColor.onSurfaceVariant)
                    .fixedSize(horizontal: false, vertical: true)
                if let answer = spellingError {
                    Text(answer)
                        .font(.footnote)
                        .foregroundStyle(LinkColor.error)
                        .accessibilityLabel("Error: \(answer)")
                }
                HStack(spacing: 16) {
                    Button(TranscriptEditRules.notNow) { withAnimation { spellingDismissed = true } }
                        .buttonStyle(.borderless)
                    Spacer(minLength: 0)
                    if addingSpelling {
                        ProgressView().controlSize(.small).accessibilityLabel("Adding")
                    }
                    Button(TranscriptEditRules.addCaller, systemImage: "plus") {
                        addingSpelling = true
                        spellingError = nil
                        Task { @MainActor in
                            let refusal = await onAddSpelling(name)
                            addingSpelling = false
                            spellingError = refusal
                            spellingAdded = refusal == nil
                        }
                    }
                    .buttonStyle(.bordered)
                    .buttonBorderShape(.capsule)
                    .disabled(addingSpelling)
                }
                .font(.subheadline.weight(.medium))
                .padding(.top, 4)
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 12)
        }
    }
}

/// One turn: the owner's on the right, the other party's (and the assistant's) on the left.
struct TurnView: View {
    var turn: TranscriptTurn
    var showName: Bool
    /// Unfolded: wider bubbles.
    var wide = false
    /// The text can be selected; off where a tap opens the correction instead.
    var selectable = true

    var body: some View {
        let mine = turn.who == .owner
        VStack(alignment: mine ? .trailing : .leading, spacing: 2) {
            Text(showName ? "\(turn.name) · \(turn.time)" : turn.time)
                .font(.caption)
                .foregroundStyle(LinkColor.onSurfaceVariant)
                .lineLimit(1)
                .padding(.horizontal, 6)
            bubbleText
                .padding(.horizontal, 14)
                .padding(.vertical, 9)
                .background(background, in: RoundedRectangle(cornerRadius: 18, style: .continuous))
                .frame(maxWidth: wide ? 560 : 300, alignment: mine ? .trailing : .leading)
        }
        .frame(maxWidth: .infinity, alignment: mine ? .trailing : .leading)
        .padding(.leading, mine ? 48 : 16)
        .padding(.trailing, mine ? 16 : 48)
        .padding(.top, showName ? 10 : 4)
        .accessibilityElement(children: .combine)
        .accessibilityLabel("\(turn.name), \(turn.time): \(turn.text)")
    }

    @ViewBuilder private var bubbleText: some View {
        let text = Text(turn.text).font(.body).foregroundStyle(foreground)
        if selectable {
            text.textSelection(.enabled)
        } else {
            text.contentShape(Rectangle())
        }
    }

    private var background: Color {
        switch turn.who {
        case .owner: LinkColor.primaryContainer
        case .remote: LinkColor.groupedRow
        case .assistant: LinkColor.quietContainer
        }
    }

    private var foreground: Color {
        switch turn.who {
        case .owner: LinkColor.onPrimaryContainer
        case .remote: LinkColor.onSurface
        case .assistant: LinkColor.onQuietContainer
        }
    }
}

/// The quiet mark a call with a transcript carries in Recents and on a person page.
struct TranscriptMarkView: View {
    var mark: TranscriptMark

    var body: some View {
        Image(systemName: mark == .ready ? "text.alignleft" : "hourglass")
            .font(.caption2.weight(.semibold))
            .foregroundStyle(LinkColor.onSurfaceVariant)
            .accessibilityLabel(TranscriptRules.markText(mark))
    }
}

/// Settings › Calls › Transcripts: Link's switch, with a change on its way made on it.
public struct TranscriptsUiState: Sendable, Equatable {
    public var transcripts: Transcripts
    /// A change is on its way (in any group): the switch is off.
    public var saving: Bool
    /// This switch's own change is on its way: the spinner shows.
    public var sending: Bool
    public var error: String?
    /// The Vocabulary row's line; nil hides the row.
    public var vocabulary: String?

    public init(transcripts: Transcripts, saving: Bool = false, sending: Bool = false, error: String? = nil, vocabulary: String? = nil) {
        self.transcripts = transcripts
        self.saving = saving
        self.sending = sending
        self.error = error
        self.vocabulary = vocabulary
    }
}
