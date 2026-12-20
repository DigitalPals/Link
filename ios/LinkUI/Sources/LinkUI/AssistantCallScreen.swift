import LinkKit
import SwiftUI

/// What the view of the call the assistant has shows (contract 4.16): plain values from
/// `AssistantLiveModel`. Never logged: the turns are private.
public struct AssistantCallUiState: Sendable, Equatable, CustomStringConvertible {
    /// The caller as Recents names them: the contact's name, the number, "Withheld number".
    public var who: String
    /// Under a contact's name: "06 1234 5678 · Mobile".
    public var numberLine: String?
    public var phase: LiveCallPhase
    public var turns: [LiveTurn]
    /// An older Link without the live transcript: it says so instead.
    public var transcriptMissing: Bool
    /// Pick up works now (the assistant talks with the caller and this phone has no call).
    public var canPickUp: Bool
    /// Why Pick up didn't start.
    public var pickupError: String?
    /// The call's Link can hand it over: an older one can't (no Pick up at all).
    public var pickUpOffered: Bool
    /// The Pixel labelled the call suspected spam (contract 4.19): the label under the caller.
    public var suspectedSpam: Bool

    public init(
        who: String, numberLine: String? = nil, phase: LiveCallPhase, turns: [LiveTurn] = [], transcriptMissing: Bool = false,
        canPickUp: Bool = false, pickupError: String? = nil, pickUpOffered: Bool = true, suspectedSpam: Bool = false
    ) {
        self.who = who
        self.numberLine = numberLine
        self.phase = phase
        self.turns = turns
        self.transcriptMissing = transcriptMissing
        self.canPickUp = canPickUp
        self.pickupError = pickupError
        self.pickUpOffered = pickUpOffered
        self.suspectedSpam = suspectedSpam
    }

    /// The Pick up button shows: while the assistant talks with the caller, on a Link that hands
    /// calls over.
    var showsPickUp: Bool { pickUpOffered && (phase == .assistant || canPickUp) }

    /// Never the text.
    public var description: String {
        "AssistantCallUiState(\(phase), \(turns.count) turns, pick up: \(canPickUp)\(suspectedSpam ? ", suspected spam" : ""))"
    }

    /// What the bottom says while Pick up isn't there.
    var footer: String? {
        switch phase {
        case .loading: nil
        case .unreachable: ReceptionistRules.liveUnreachable
        case .connecting, .assistant: canPickUp ? nil : pickupError
        case .screening: "Your phones ring now."
        case .pickedUpElsewhere, .pickedUpHere, .ended: nil
        }
    }
}

/// The call the assistant has, open from Recents' bar or the `assistant.answered` notification:
/// the caller, what is said as a chat (the caller on the left, the assistant on the right, what
/// is still being said unfinished), and Pick up. It keeps the newest turn in view while the
/// person is at the bottom, and leaves the list where it is while they read further up.
public struct AssistantCallScreen: View {
    var state: AssistantCallUiState
    var onPickUp: () -> Void

    @Environment(\.foldSplit) private var split
    @Environment(\.verticalSizeClass) private var verticalSizeClass
    @Environment(\.dynamicTypeSize) private var typeSize
    /// The list shows its end: new text keeps it there.
    @State private var atEnd = true

    public init(state: AssistantCallUiState, onPickUp: @escaping () -> Void = {}) {
        self.state = state
        self.onPickUp = onPickUp
    }

    public var body: some View {
        // The caller and where the call is stay in view at the top, Pick up at the bottom;
        // what is said scrolls between them (no insets, so its end is simply its end).
        VStack(spacing: 0) {
            header
            transcript
                .background(Self.card.fill(Color.white.opacity(0.07)))
                .overlay(Self.card.strokeBorder(Color.white.opacity(0.12), lineWidth: 0.5))
                .clipShape(Self.card)
                .padding(.horizontal, 12)
            bottom
        }
        // The caller's colour, as on the call screens; white text in light mode too.
        .callBackdrop(CallStyle.colours(contactName: contactName))
        .toolbarColorScheme(.dark, for: .navigationBar)
        .navigationTitle(ReceptionistRules.liveTitle)
        .navigationBarTitleDisplayMode(.inline)
    }

    /// What is said sits on a faint frosted card.
    private static let card = RoundedRectangle(cornerRadius: 26, style: .continuous)

    /// The caller's name when they are a contact (`numberLine` is there only for a contact).
    private var contactName: String? { state.numberLine == nil ? nil : state.who }

    private var transcript: some View {
        ScrollViewReader { proxy in
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 0) {
                    content
                    Color.clear.frame(height: 1).id(Self.end)
                }
                .padding(.top, 6)
                .padding(.bottom, 16)
            }
            .defaultScrollAnchor(.bottom, for: .initialOffset)
            .scrollBounceBehavior(.basedOnSize)
            // What scrolled up fades out at the card's top instead of being cut off.
            .mask {
                VStack(spacing: 0) {
                    LinearGradient(colors: [.clear, .black], startPoint: .top, endPoint: .bottom).frame(height: 22)
                    Color.black
                }
            }
            .onScrollGeometryChange(for: Bool.self) { geo in
                geo.visibleRect.maxY >= geo.contentSize.height - 40
            } action: { _, end in
                atEnd = end
            }
            .task {
                // Opens on what is said now (after the first layout, so it lands at the end).
                await Task.yield()
                proxy.scrollTo(Self.end, anchor: .bottom)
            }
            .onChange(of: state.turns) { old, new in
                // Only while the person is at the end (or nothing showed yet): reading back up
                // is never interrupted.
                guard old != new, atEnd || old.isEmpty else { return }
                withAnimation(.easeOut(duration: 0.2)) { proxy.scrollTo(Self.end, anchor: .bottom) }
            }
            .overlay(alignment: .bottom) {
                if !atEnd && !state.turns.isEmpty {
                    Button {
                        withAnimation(.easeOut(duration: 0.2)) { proxy.scrollTo(Self.end, anchor: .bottom) }
                    } label: {
                        Label("Latest", systemImage: "arrow.down")
                            .font(.subheadline.weight(.medium))
                    }
                    .buttonStyle(.borderedProminent)
                    .buttonBorderShape(.capsule)
                    .controlSize(.small)
                    .padding(.bottom, 10)
                    .accessibilityHint("Shows what is said now")
                }
            }
        }
    }

    private static let end = "end"

    private var compact: Bool { verticalSizeClass == .compact && !split }

    /// The caller and where the call is: their face, name and number over the assistant's
    /// state in a glass capsule; on a phone on its side, one row.
    @ViewBuilder private var header: some View {
        if compact {
            HStack(alignment: .center, spacing: 12) {
                CallFace(contactName: contactName, contactId: nil, size: 44)
                VStack(alignment: .leading, spacing: 2) {
                    Text(state.who)
                        .font(.title3.weight(.bold))
                        .foregroundStyle(CallStyle.text)
                        .lineLimit(2)
                        .accessibilityAddTraits(.isHeader)
                    if state.suspectedSpam {
                        SpamMark()
                            .padding(.vertical, 2)
                    }
                    if let status = LiveTranscriptRules.status(state.phase) {
                        HStack(spacing: 6) {
                            AssistantOrb(active: active, size: 20)
                            Text(status)
                                .font(.subheadline.weight(.medium))
                                .foregroundStyle(state.phase == .ended ? CallStyle.secondaryText : CallStyle.text)
                        }
                        .padding(.top, 2)
                    }
                }
                Spacer(minLength: 0)
            }
            .padding(.horizontal, 16)
            .padding(.top, 4)
            .padding(.bottom, 8)
            .accessibilityElement(children: .combine)
        } else {
            VStack(spacing: 0) {
                // The largest text sizes keep the room for what is said and Pick up.
                if !typeSize.isAccessibilitySize {
                    CallFace(contactName: contactName, contactId: nil, size: 64)
                        .padding(.bottom, 10)
                }
                Text(state.who)
                    .font(.title.weight(.bold))
                    .foregroundStyle(CallStyle.text)
                    .multilineTextAlignment(.center)
                    .lineLimit(2)
                    .minimumScaleFactor(0.7)
                    .accessibilityAddTraits(.isHeader)
                if let line = state.numberLine {
                    Text(line)
                        .font(.subheadline)
                        .foregroundStyle(CallStyle.secondaryText)
                        .multilineTextAlignment(.center)
                        .padding(.top, 2)
                }
                if state.suspectedSpam {
                    SpamMark()
                        .padding(.top, 6)
                }
                if let status = LiveTranscriptRules.status(state.phase) {
                    HStack(spacing: 10) {
                        AssistantOrb(active: active, size: 28)
                        Text(status)
                            .font(.headline)
                            .foregroundStyle(state.phase == .ended ? CallStyle.secondaryText : CallStyle.text)
                            .multilineTextAlignment(.leading)
                            // Large text wraps rather than losing the end.
                            .fixedSize(horizontal: false, vertical: true)
                    }
                    .padding(.leading, 6)
                    .padding(.trailing, 16)
                    .padding(.vertical, 6)
                    // A capsule on one line, a rounded box when large text wraps.
                    .glassEffect(CallStyle.glass, in: RoundedRectangle(cornerRadius: 22, style: .continuous))
                    .padding(.top, 12)
                }
            }
            .frame(maxWidth: .infinity)
            .padding(.horizontal, 16)
            .padding(.top, 8)
            .padding(.bottom, 14)
            .accessibilityElement(children: .combine)
        }
    }

    /// The assistant talks with the caller (or is about to): its mark pulses.
    private var active: Bool { state.phase == .assistant || state.phase == .connecting }

    @ViewBuilder private var content: some View {
        if state.phase == .loading && state.turns.isEmpty {
            HStack {
                Spacer()
                ProgressView().accessibilityLabel("Loading")
                Spacer()
            }
            .padding(.vertical, 32)
        } else if state.transcriptMissing && state.turns.isEmpty {
            note(ReceptionistRules.noLiveTranscript)
        } else if state.turns.isEmpty {
            if state.phase != .ended { note(ReceptionistRules.nothingSaid) }
        } else {
            ForEach(Array(state.turns.enumerated()), id: \.element.id) { i, turn in
                LiveTurnView(turn: turn, showName: i == 0 || state.turns[i - 1].who != turn.who, wide: split)
            }
        }
    }

    private func note(_ text: String) -> some View {
        Text(text)
            .font(.subheadline)
            .foregroundStyle(CallStyle.secondaryText)
            .frame(maxWidth: .infinity, alignment: .center)
            .multilineTextAlignment(.center)
            .padding(.horizontal, 24)
            .padding(.vertical, 24)
    }

    /// Pick up while the assistant talks (green: it answers the call); otherwise why not, or
    /// nothing.
    @ViewBuilder private var bottom: some View {
        if state.showsPickUp || state.footer != nil {
            VStack(spacing: 8) {
                if state.showsPickUp {
                    Group {
                        if compact {
                            // A phone on its side keeps the room for what is said.
                            Button(action: onPickUp) {
                                Label(ReceptionistRules.pickUp, systemImage: "phone.fill")
                                    .font(.headline)
                                    .foregroundStyle(state.canPickUp ? LinkColor.onCall : CallStyle.text.opacity(0.4))
                                    .frame(maxWidth: 360, minHeight: 44)
                                    .background(Capsule().fill(state.canPickUp ? LinkColor.callGreen : CallStyle.offFill))
                            }
                            .buttonStyle(.plain)
                            .disabled(!state.canPickUp)
                        } else {
                            RoundCallButton(
                                label: ReceptionistRules.pickUp, symbol: "phone.fill", color: LinkColor.callGreen, enabled: state.canPickUp,
                                size: 68, action: onPickUp
                            )
                        }
                    }
                    .accessibilityHint(ReceptionistRules.pickUpLine)
                    .probe("pick up")
                    if state.pickupError != nil || !compact {
                        Text(state.pickupError ?? ReceptionistRules.pickUpLine)
                            .font(.footnote)
                            .foregroundStyle(state.pickupError == nil ? CallStyle.secondaryText : LinkColor.error)
                            .multilineTextAlignment(.center)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                } else if let footer = state.footer {
                    Text(footer)
                        .font(.subheadline)
                        .foregroundStyle(CallStyle.secondaryText)
                        .multilineTextAlignment(.center)
                }
            }
            .frame(maxWidth: .infinity)
            .padding(.horizontal, 24)
            .padding(.top, compact ? 8 : 14)
            .padding(.bottom, compact ? 8 : 16)
        }
    }
}

/// The assistant's mark: its symbol on a purple gradient, pulsing while it talks.
private struct AssistantOrb: View {
    var active: Bool
    var size: CGFloat

    var body: some View {
        Image(systemName: CallSymbol.assistant)
            .font(.system(size: size * 0.48, weight: .semibold))
            .foregroundStyle(.white)
            .frame(width: size, height: size)
            .background(Circle().fill(LinkColor.avatarGradient(LinkColor.avatars[4])))
            .symbolEffect(.pulse, options: .repeating, isActive: active)
            .accessibilityHidden(true)
    }
}

/// One turn of the live transcript: the caller on the left, the assistant (who speaks for the owner)
/// on the right. Text still being said is fainter, ends in "…" and is read as unfinished.
struct LiveTurnView: View {
    var turn: LiveTurn
    var showName: Bool
    var wide = false

    var body: some View {
        let right = turn.who == .assistant
        VStack(alignment: right ? .trailing : .leading, spacing: 2) {
            if showName {
                Text("\(turn.name) · \(turn.time)")
                    .font(.caption.weight(.medium))
                    .foregroundStyle(CallStyle.secondaryText)
                    .lineLimit(1)
                    .padding(.horizontal, 6)
            }
            Text(turn.final ? turn.text : turn.text + " …")
                .font(.body)
                .foregroundStyle(foreground.opacity(turn.final ? 1 : 0.72))
                .textSelection(.enabled)
                .padding(.horizontal, 14)
                .padding(.vertical, 9)
                .background(background.opacity(turn.final ? 1 : 0.6), in: RoundedRectangle(cornerRadius: 18, style: .continuous))
                .overlay {
                    if !turn.final {
                        RoundedRectangle(cornerRadius: 18, style: .continuous)
                            .strokeBorder(foreground.opacity(0.3), style: StrokeStyle(lineWidth: 1, dash: [4, 3]))
                    }
                }
                .frame(maxWidth: wide ? 560 : 300, alignment: right ? .trailing : .leading)
        }
        .frame(maxWidth: .infinity, alignment: right ? .trailing : .leading)
        .padding(.leading, right ? 48 : 16)
        .padding(.trailing, right ? 16 : 48)
        .padding(.top, showName ? 10 : 4)
        .accessibilityElement(children: .combine)
        .accessibilityLabel("\(turn.name), \(turn.time): \(turn.text)\(turn.final ? "" : ", still speaking")")
    }

    /// On the call's backdrop: the caller on frosted white, the assistant on its purple.
    private var background: Color { turn.who == .assistant ? Color(rgb: 0x7B57E0).opacity(0.55) : Color.white.opacity(0.14) }
    private var foreground: Color { CallStyle.text }
}

/// The Transcribe switch on the keypad and the call screens (contract 4.14): grey while off,
/// filled while on, with a lock once the recording runs and can't be stopped. On a call's
/// backdrop: frosted glass while off, white while on.
struct TranscribeChip: View {
    var state: TranscribeSwitch
    var action: (Bool) -> Void

    @Environment(\.callBackdrop) private var onBackdrop

    var body: some View {
        let on = state != .off
        Button { action(!on) } label: {
            HStack(spacing: 6) {
                Image(systemName: state == .locked ? "lock.fill" : (on ? "text.bubble.fill" : "text.bubble"))
                    .imageScale(.small)
                Text(TranscribeRules.title)
                    .font(.subheadline.weight(.medium))
            }
            .foregroundStyle(foreground(on))
            .padding(.horizontal, 14)
            .frame(minHeight: 34)
            .modifier(TranscribeChipBackground(on: on, glass: onBackdrop, enabled: state != .locked))
        }
        .buttonStyle(.plain)
        .disabled(state == .locked)
        .accessibilityLabel(TranscribeRules.title)
        .accessibilityValue(on ? "On" : "Off")
        .accessibilityAddTraits(.isToggle)
        .accessibilityHint(state == .locked ? TranscribeRules.lockedLine : (on ? TranscribeRules.onLine : ""))
        .probe("transcribe")
    }

    private func foreground(_ on: Bool) -> Color {
        if onBackdrop { return on ? CallStyle.onGlyph : CallStyle.text }
        return on ? LinkColor.onPrimaryContainer : LinkColor.onSurfaceVariant
    }
}

private struct TranscribeChipBackground: ViewModifier {
    var on: Bool
    var glass: Bool
    var enabled: Bool

    func body(content: Content) -> some View {
        if glass {
            content.callGlass(on: on, interactive: enabled, in: Capsule())
        } else {
            content.background(on ? LinkColor.primaryContainer : LinkColor.surfaceContainerHigh, in: Capsule())
        }
    }
}
