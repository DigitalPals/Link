import LinkKit
import SwiftUI

/// What the call screens say, from a `CallUi`.
public enum CallText {
    /// The caller, as CallKit names it too (`CallUi.callerTitle`): the contact's name, the
    /// number ("Voicemail" for 1233), "Withheld number", "Unknown number" once the caller
    /// is known to have no number, or "Link" while a push without a caller waits for it.
    public static func title(_ call: CallUi) -> String { call.callerTitle }

    /// "Missed call · the caller hung up".
    public static func endLine(_ call: CallUi) -> String? {
        call.end.map { [$0.title, $0.detail].compactMap { $0 }.joined(separator: " · ") }
    }

    /// "03:12", "Calling…", or "Call ended · 12:31". A connected call still waiting for the
    /// Pixel's audio says "Connecting…", as before it connected.
    public static func status(_ call: CallUi, now: Date) -> String {
        switch call.phase {
        case .ringing: "Incoming call"
        case .answering: connecting(call)
        case .calling: "Calling…"
        case .connected where call.audioPending: connecting(call)
        case .connected: call.connectedAt.map { CallRules.timer(now.timeIntervalSince($0)) } ?? "Connected"
        case .ended: endLine(call) ?? "Call ended"
        }
    }

    private static func connecting(_ call: CallUi) -> String { call.pickup ? "Picking up…" : "Connecting…" }

    /// Ringing, and the endings of a call this phone never answered, use the incoming screen.
    public static func showsIncomingScreen(_ call: CallUi) -> Bool {
        call.phase == .ringing || (call.phase == .ended && call.isIncoming && call.connectedAt == nil)
    }

    public static func routeLabel(_ route: AudioRoute) -> String {
        switch route.type {
        case .earpiece: "Phone"
        case .speaker: "Speaker"
        case .wired: "Wired headset"
        case .bluetooth: route.name
        }
    }

    static func routeSymbol(_ type: RouteType) -> String {
        switch type {
        case .earpiece: "iphone"
        case .speaker: "speaker.wave.2.fill"
        case .bluetooth: "headphones"
        case .wired: "headphones"
        }
    }
}

/// The call on screen, covering everything: the incoming screen while it rings (CallKit
/// shows its own too), then the in-call screen, then the end for a moment.
public struct CallScreen: View {
    var call: CallUi
    var now: Date
    /// The caller's or callee's address-book id: their photo in place of the symbol.
    var contactId: String?
    var keypadOpen: Bool
    var onAnswer: () -> Void
    var onDecline: () -> Void
    var onMute: (Bool) -> Void
    var onToggleKeypad: () -> Void
    var onDtmf: (Character) -> Void
    var onSelectRoute: @MainActor (String) -> Void
    var onEnd: () -> Void
    /// The Transcribe switch (contract 4.14), on the incoming and the in-call screen; nil hides it.
    var transcribe: TranscribeSwitch?
    var onTranscribe: (Bool) -> Void
    /// Decline sends the ring to the assistant (Settings › Assistant): the incoming screen says so.
    var declineToAssistant: Bool

    public init(
        call: CallUi,
        now: Date,
        contactId: String? = nil,
        keypadOpen: Bool = false,
        transcribe: TranscribeSwitch? = nil,
        declineToAssistant: Bool = false,
        onAnswer: @escaping () -> Void = {},
        onDecline: @escaping () -> Void = {},
        onMute: @escaping (Bool) -> Void = { _ in },
        onToggleKeypad: @escaping () -> Void = {},
        onDtmf: @escaping (Character) -> Void = { _ in },
        onSelectRoute: @escaping @MainActor (String) -> Void = { _ in },
        onEnd: @escaping () -> Void = {},
        onTranscribe: @escaping (Bool) -> Void = { _ in }
    ) {
        self.call = call
        self.now = now
        self.contactId = contactId
        self.keypadOpen = keypadOpen
        self.transcribe = transcribe
        self.declineToAssistant = declineToAssistant
        self.onTranscribe = onTranscribe
        self.onAnswer = onAnswer
        self.onDecline = onDecline
        self.onMute = onMute
        self.onToggleKeypad = onToggleKeypad
        self.onDtmf = onDtmf
        self.onSelectRoute = onSelectRoute
        self.onEnd = onEnd
    }

    public var body: some View {
        Group {
            if CallText.showsIncomingScreen(call) {
                IncomingCall(
                    call: call, now: now, contactId: contactId, declineToAssistant: declineToAssistant, transcribe: transcribe,
                    onAnswer: onAnswer, onDecline: onDecline, onTranscribe: onTranscribe
                )
            } else {
                InCall(
                    call: call, now: now, contactId: contactId, keypadOpen: keypadOpen, transcribe: transcribe, onMute: onMute,
                    onToggleKeypad: onToggleKeypad, onDtmf: onDtmf, onSelectRoute: onSelectRoute, onEnd: onEnd, onTranscribe: onTranscribe
                )
            }
        }
        // The caller's colour fills the screen, the same in light and dark mode.
        .callBackdrop(CallStyle.colours(contactName: CallStyle.contactName(call)))
    }
}

/// One column (at most 480 pt) on the outer screen: who at the top, their face in the middle,
/// the buttons at the bottom. Unfolded, who and the face on the left of the hinge and the
/// buttons on the right; on a short screen (a phone on its side) the same two columns, so the
/// buttons never scroll away. `face` gets the size that fits.
private struct CallLayout<Info: View, Face: View, Controls: View>: View {
    @Environment(\.foldSplit) private var split
    @Environment(\.verticalSizeClass) private var verticalSizeClass
    /// The buttons in the middle of their pane (in a call), else at its bottom (ringing).
    var centred = false
    @ViewBuilder var info: Info
    @ViewBuilder var face: (CGFloat) -> Face
    @ViewBuilder var controls: Controls

    var body: some View {
        if split || verticalSizeClass == .compact {
            FoldSplit {
                ScrollFill {
                    Spacer(minLength: 0)
                    info
                    face(split ? 112 : 64)
                        .padding(.top, split ? 32 : 14)
                    Spacer(minLength: 24)
                }
            } right: {
                VStack(spacing: 0) {
                    Spacer(minLength: 0)
                    controls
                    if centred { Spacer(minLength: 0) }
                }
            }
        } else {
            GeometryReader { geo in
                ScrollFill(maxWidth: 480) {
                    info
                    Spacer(minLength: 16)
                    face(geo.size.height >= 640 ? 112 : 88)
                    Spacer(minLength: 16)
                    controls
                }
            }
        }
    }
}

/// Who: a small line saying how the call came, the name or number big and bold, the number
/// under a contact's name, and the suspected-spam mark.
private struct CallHeader: View {
    var via: String
    var title: String
    var detail: String?
    var titleSize: CGFloat = 34
    /// The Pixel labelled the call suspected spam (contract 4.19): the label under the caller.
    var suspectedSpam = false

    @ScaledMetric(relativeTo: .largeTitle) private var scale: CGFloat = 1
    @Environment(\.verticalSizeClass) private var verticalSizeClass
    @Environment(\.foldSplit) private var split

    var body: some View {
        let compact = verticalSizeClass == .compact && !split
        VStack(spacing: 0) {
            Text(via)
                .font(.subheadline.weight(.medium))
                .foregroundStyle(CallStyle.secondaryText)
                .multilineTextAlignment(.center)
            Text(title)
                .font(.system(size: (compact ? titleSize - 4 : titleSize) * scale, weight: .bold))
                .foregroundStyle(CallStyle.text)
                .multilineTextAlignment(.center)
                .lineLimit(2)
                .minimumScaleFactor(0.6)
                .padding(.top, 6)
                .accessibilityAddTraits(.isHeader)
            if let detail {
                Text(detail)
                    .font(.body)
                    .foregroundStyle(CallStyle.secondaryText)
                    .multilineTextAlignment(.center)
                    .padding(.top, 4)
            }
            if suspectedSpam {
                SpamMark(large: true)
                    .padding(.top, compact ? 6 : 10)
            }
        }
        .padding(.horizontal, 24)
        .padding(.top, compact ? 12 : 28)
        .accessibilityElement(children: .combine)
    }
}

// MARK: - Incoming

private struct IncomingCall: View {
    var call: CallUi
    var now: Date
    var contactId: String?
    var declineToAssistant = false
    /// Whether this call will be recorded for a transcript, changeable before answering.
    var transcribe: TranscribeSwitch?
    var onAnswer: () -> Void
    var onDecline: () -> Void
    var onTranscribe: (Bool) -> Void = { _ in }

    @State private var endedAt: Date?
    @Environment(\.verticalSizeClass) private var verticalSizeClass

    var body: some View {
        Group {
            if call.phase == .ended {
                ended
            } else {
                ringing
            }
        }
        .onAppear {
            if call.phase == .ended, endedAt == nil { endedAt = now }
        }
        .onChange(of: call.phase) { _, phase in
            if phase == .ended {
                if endedAt == nil { endedAt = now }
            } else {
                endedAt = nil
            }
        }
        .onChange(of: call.callId) {
            endedAt = call.phase == .ended ? now : nil
        }
    }

    private var ringing: some View {
        let detail: String? = if let line = call.numberLine {
            line
        } else if let number = call.number {
            PhoneFormat.kindLabel(number)
        } else if !call.numberLoaded && !call.serverReachable {
            "Number not loaded yet"
        } else {
            nil
        }
        let compact = verticalSizeClass == .compact
        return CallLayout {
            CallHeader(
                via: call.screened ? "\(ReceptionistRules.screened) · Link" : "Incoming call · Link",
                title: CallText.title(call),
                detail: detail,
                suspectedSpam: call.suspectedSpam
            )
            if call.screened {
                ScreenedCard(call: call)
                    .padding(.horizontal, 24)
                    .padding(.top, compact ? 14 : 20)
            }
            if !call.serverReachable {
                ToneCard(tone: .warn) {
                    Banner(symbol: "icloud.slash", title: "Can't reach the Link server.", text: "Answering needs Wi-Fi at home or Tailscale. Trying again…")
                }
                .padding(.horizontal, 24)
                .padding(.top, compact ? 14 : 20)
            }
        } face: { size in
            // A screened ring shows what the caller told the assistant in the face's place.
            if !call.screened {
                CallFace(contactName: CallStyle.contactName(call), contactId: contactId, size: size)
            }
        } controls: {
            // The first ring's Decline sends the call to the assistant (Settings › Assistant).
            let toAssistant = declineToAssistant && call.serverReachable && !call.screened
            VStack(spacing: 0) {
                if let transcribe {
                    TranscribeChip(state: transcribe, action: onTranscribe)
                        .padding(.bottom, call.transcribeError == nil ? (compact ? 12 : 20) : 6)
                    if let error = call.transcribeError {
                        TranscribeErrorLine(text: error)
                            .padding(.bottom, compact ? 12 : 20)
                    }
                }
                if toAssistant {
                    Label(ReceptionistRules.declineLine(true), systemImage: CallSymbol.assistant)
                        .font(.footnote)
                        .foregroundStyle(CallStyle.secondaryText)
                        .multilineTextAlignment(.center)
                        .padding(.horizontal, 24)
                        .padding(.bottom, compact ? 10 : 18)
                }
                HStack {
                    RoundCallButton(label: call.serverReachable ? "Decline" : "Silence", symbol: "phone.down.fill", color: LinkColor.callRed, action: onDecline)
                        .accessibilityHint(toAssistant ? ReceptionistRules.declineLine(true) : "")
                        .probe("decline")
                    Spacer()
                    RoundCallButton(label: "Answer", symbol: "phone.fill", color: LinkColor.callGreen, enabled: call.serverReachable, action: onAnswer)
                        .probe("answer")
                }
                .padding(.horizontal, 40)
            }
            .padding(.bottom, compact ? 16 : 32)
            .frame(maxWidth: 420)
        }
    }

    private var ended: some View {
        let end = call.end
        let number = call.knownCaller
        let at = SettingsText.format(endedAt ?? now, "HH:mm", .current)
        // What happened, in the colour it means, on glass.
        let symbol: (name: String, colour: Color) = if end == CallRules.answeredElsewhere {
            ("iphone", LinkColor.primary)
        } else if end == CallRules.assistantAnswered || end == CallRules.assistantBack || end?.title == ReceptionistRules.sent
                    || end?.detail == ReceptionistRules.carriesOn {
            (CallSymbol.assistant, LinkColor.onQuietContainer)
        } else if end?.missed == true {
            ("phone.arrow.down.left", LinkColor.error)
        } else {
            ("phone.down.fill", CallStyle.secondaryText)
        }
        return CallLayout {
            CallHeader(
                via: "Link",
                title: end?.title ?? "Call ended",
                detail: [number, at].compactMap { $0 }.joined(separator: " · "),
                titleSize: 28,
                suspectedSpam: call.suspectedSpam
            )
            if let detail = end?.detail {
                Text(RecentRowView.capitalizedFirst(detail))
                    .font(.subheadline)
                    .foregroundStyle(CallStyle.secondaryText)
                    .multilineTextAlignment(.center)
                    .padding(.horizontal, 24)
                    .padding(.top, 6)
            }
        } face: { size in
            BigAvatar(symbol: symbol.name, container: .clear, content: symbol.colour, size: size, glass: true)
        } controls: {
            Text("This closes by itself.")
                .font(.subheadline)
                .foregroundStyle(CallStyle.secondaryText)
                .padding(.bottom, 48)
        }
    }
}

/// A call the assistant put through (contract 4.16): who the caller said they are and why they
/// call, from the call view; until it arrives, only that the assistant screened it.
private struct ScreenedCard: View {
    var call: CallUi

    var body: some View {
        let shape = RoundedRectangle(cornerRadius: 22, style: .continuous)
        VStack(alignment: .leading, spacing: 4) {
            Label(ReceptionistRules.screened, systemImage: CallSymbol.assistant)
                .font(.subheadline.weight(.semibold))
                .foregroundStyle(CallStyle.secondaryText)
            if let name = call.screenedName {
                Text(name)
                    .font(.title3.weight(.semibold))
                    .padding(.top, 4)
            }
            if let reason = call.screenedReason {
                Text(reason)
                    .font(.body)
                    .lineLimit(4)
                    .padding(.top, call.screenedName == nil ? 4 : 0)
            }
        }
        .foregroundStyle(CallStyle.text)
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(16)
        .glassEffect(CallStyle.glass, in: shape)
        .accessibilityElement(children: .combine)
    }
}

// MARK: - In call

private struct InCall: View {
    var call: CallUi
    var now: Date
    var contactId: String?
    var keypadOpen: Bool
    var transcribe: TranscribeSwitch?
    var onMute: (Bool) -> Void
    var onToggleKeypad: () -> Void
    var onDtmf: (Character) -> Void
    var onSelectRoute: @MainActor (String) -> Void
    var onEnd: () -> Void
    var onTranscribe: (Bool) -> Void

    @Environment(\.foldSplit) private var split
    @Environment(\.verticalSizeClass) private var verticalSizeClass

    /// Two columns: unfolded, or a short screen. The tone pad then sits beside the caller.
    private var twoColumns: Bool { split || verticalSizeClass == .compact }
    /// A phone on its side: less room above and below.
    private var compact: Bool { verticalSizeClass == .compact && !split }

    private var connected: Bool { call.phase == .connected }
    private var ended: Bool { call.phase == .ended }

    var body: some View {
        if keypadOpen && connected {
            if twoColumns {
                CallLayout(centred: true) { header } face: { face($0) } controls: { tonePad }
            } else {
                tonePad
            }
        } else {
            CallLayout(centred: true) { header } face: { face($0) } controls: { controls }
        }
    }

    private func face(_ size: CGFloat) -> some View {
        CallFace(contactName: CallStyle.contactName(call), contactId: contactId, size: size)
    }

    private var header: some View {
        VStack(spacing: 0) {
            CallHeader(
                via: "Mobile · via Link",
                title: CallText.title(call),
                detail: call.numberLine,
                suspectedSpam: call.suspectedSpam
            )
            Text(CallText.status(call, now: now))
                .font(.body.monospacedDigit())
                .foregroundStyle(CallStyle.secondaryText)
                .multilineTextAlignment(.center)
                .padding(.top, 6)
                .padding(.horizontal, 24)
            let codec = connected ? call.codec : nil
            let transcribe = ended ? nil : transcribe
            if codec != nil || transcribe != nil {
                // Side by side, or one under the other when they don't fit (large text).
                ViewThatFits(in: .horizontal) {
                    HStack(spacing: 8) { chips(codec: codec, transcribe: transcribe) }
                    VStack(spacing: 8) { chips(codec: codec, transcribe: transcribe) }
                }
                .padding(.top, compact ? 10 : 16)
                .padding(.horizontal, 16)
            }
            if transcribe != nil, let error = call.transcribeError {
                TranscribeErrorLine(text: error)
                    .padding(.top, 8)
            }
        }
    }

    @ViewBuilder private func chips(codec: String?, transcribe: TranscribeSwitch?) -> some View {
        if let codec { CodecChip(label: codec) }
        if let transcribe { TranscribeChip(state: transcribe, action: onTranscribe) }
    }

    /// Mute, Keypad and the audio output in a row of glass buttons, End alone under them.
    private var controls: some View {
        VStack(spacing: 0) {
            HStack(alignment: .top, spacing: 8) {
                ControlButton(
                    label: call.muted ? "Muted" : "Mute",
                    symbol: call.muted ? "mic.slash.fill" : "mic.fill",
                    on: call.muted,
                    enabled: !ended
                ) { onMute(!call.muted) }
                .accessibilityLabel("Mute")
                .accessibilityValue(call.muted ? "On" : "Off")
                ControlButton(label: "Keypad", symbol: "circle.grid.3x3.fill", enabled: connected, action: onToggleKeypad)
                audioButton
            }
            .padding(.horizontal, 20)
            CallPill(hangUp: true, enabled: !ended, label: "Hang up", caption: "End", action: onEnd)
                .probe("hang up")
                .padding(.top, compact ? 14 : 22)
                .padding(.bottom, compact ? 12 : 28)
        }
        .frame(maxWidth: 400)
    }

    /// Speaker on and off with one tap when the phone's earpiece and speaker are all there
    /// is; the menu of outputs with a headset. Both go through the call engine's selectRoute.
    @ViewBuilder private var audioButton: some View {
        switch AudioButton.make(routes: call.routes, current: call.route) {
        case .speaker(let on, let target):
            ControlButton(label: "Speaker", symbol: "speaker.wave.2.fill", on: on, enabled: connected) {
                onSelectRoute(target.id)
            }
            .accessibilityLabel("Speaker")
            .accessibilityValue(on ? "On" : "Off")
        case .menu, .none:
            routeMenu
        }
    }

    /// The menu holds only the circle: a menu draws its glass around the whole of its label, so
    /// the output's name sits under it, as under the other buttons (and is read with the menu).
    private var routeMenu: some View {
        let route = call.route
        let label = route.map(CallText.routeLabel) ?? "Phone"
        let enabled = connected && !call.routes.isEmpty
        return VStack(spacing: 8) {
            Menu {
                Picker("Audio output", selection: Binding(get: { call.route?.id ?? "" }, set: onSelectRoute)) {
                    ForEach(call.routes) { r in
                        Label(CallText.routeLabel(r), systemImage: CallText.routeSymbol(r.type)).tag(r.id)
                    }
                }
            } label: {
                CallControlCircle(symbol: CallText.routeSymbol(route?.type ?? .earpiece), on: route?.type == .speaker, interactive: false)
            }
            .buttonStyle(.plain)
            .disabled(!enabled)
            .accessibilityLabel("Audio output: \(label)")
            CallControlLabel(text: label)
                .accessibilityHidden(true)
        }
        .opacity(enabled ? 1 : 0.4)
        .frame(maxWidth: .infinity)
    }

    /// The tones: who and the timer at the top (beside the pad in two columns), the tones sent,
    /// round glass keys, then Hide and End.
    private var tonePad: some View {
        GeometryReader { geo in
            let tight = verticalSizeClass == .compact
            let rowSpacing: CGFloat = tight ? 8 : 14
            let endSize: CGFloat = tight ? 56 : 68
            // What isn't keys: the caller and the timer, the tones sent with room around them,
            // and End's row.
            let fixed: CGFloat = (twoColumns ? 0 : 72) + (tight ? 64 : 76) + endSize + (tight ? 22 : 42)
            let keyHeight = min(78, max(KeypadLayout.minKeyHeight, (geo.size.height - fixed - 3 * rowSpacing) / 4))
            VStack(spacing: 0) {
                if !twoColumns {
                    Text(CallText.title(call))
                        .font(.title3.weight(.bold))
                        .foregroundStyle(CallStyle.text)
                        .lineLimit(1)
                        .minimumScaleFactor(0.7)
                        .padding(.horizontal, 24)
                        .padding(.top, 20)
                    let codec = call.codec.map { $0.hasPrefix("HD voice") ? "HD voice" : $0 }
                    Text([CallText.status(call, now: now), codec].compactMap { $0 }.joined(separator: " · "))
                        .font(.subheadline.monospacedDigit())
                        .foregroundStyle(CallStyle.secondaryText)
                        .padding(.top, 2)
                }
                Spacer(minLength: tight ? 4 : 8)
                Text(call.dtmf.isEmpty ? " " : call.dtmf.map(String.init).joined(separator: " "))
                    .font(.system(size: tight ? 30 : 36, weight: .regular))
                    .foregroundStyle(CallStyle.text)
                    .lineLimit(1)
                    .minimumScaleFactor(0.5)
                    .truncationMode(.head)
                    .padding(.horizontal, 24)
                    .accessibilityLabel(call.dtmf.isEmpty ? "No tones sent" : "Tones sent: " + call.dtmf.map(String.init).joined(separator: " "))
                Spacer(minLength: tight ? 4 : 8)
                TonePad(keyHeight: keyHeight, spacing: rowSpacing, onKey: onDtmf)
                    .frame(maxWidth: 300)
                    .padding(.horizontal, 24)
                HStack {
                    Button("Hide", action: onToggleKeypad)
                        .font(.body.weight(.semibold))
                        .foregroundStyle(CallStyle.text)
                        .buttonStyle(.plain)
                        .frame(width: 80, height: 48)
                        .contentShape(Rectangle())
                    Spacer()
                    CallPill(hangUp: true, label: "Hang up", size: endSize, action: onEnd)
                        .probe("hang up")
                    Spacer()
                    Color.clear.frame(width: 80, height: 48)
                }
                .frame(maxWidth: 300)
                .padding(.horizontal, 24)
                .padding(.top, tight ? 10 : 18)
                .padding(.bottom, tight ? 12 : 24)
            }
            .frame(width: geo.size.width, height: geo.size.height)
        }
    }
}

/// A Transcribe change Link didn't make, under the switch (which shows what Link has).
private struct TranscribeErrorLine: View {
    var text: String

    var body: some View {
        Label(text, systemImage: "exclamationmark.circle")
            .font(.footnote.weight(.medium))
            .foregroundStyle(LinkColor.error)
            .multilineTextAlignment(.center)
            .padding(.horizontal, 24)
            .probe("transcribe error")
    }
}

/// The codec as a frosted glass capsule under the timer: "HD voice · G.722" with a waveform.
private struct CodecChip: View {
    var label: String

    var body: some View {
        let hd = label.hasPrefix("HD voice")
        HStack(spacing: 6) {
            if hd { Image(systemName: "waveform").font(.subheadline.weight(.semibold)) }
            Text(label).font(.subheadline.weight(.semibold))
        }
        .foregroundStyle(hd ? CallStyle.text : CallStyle.secondaryText)
        .padding(.leading, hd ? 12 : 14)
        .padding(.trailing, 14)
        .frame(minHeight: 34)
        .glassEffect(CallStyle.glass, in: Capsule())
    }
}

private struct ControlButton: View {
    var label: String
    var symbol: String
    var on = false
    var enabled = true
    var action: () -> Void

    var body: some View {
        Button(action: action) {
            CallControlFace(label: label, symbol: symbol, on: on, enabled: enabled)
        }
        .buttonStyle(.plain)
        .disabled(!enabled)
        .frame(maxWidth: .infinity)
    }
}
