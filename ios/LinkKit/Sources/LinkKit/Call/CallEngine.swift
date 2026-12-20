import Foundation
import Observation

@MainActor
public protocol CallEngineListener: AnyObject, Sendable {
    func callFinished()
    func unauthorized()
    func deviceChanged(_ device: DeviceView)
    func reachabilityChanged(_ reachable: Bool)
    /// The event stream's `sms` event.
    func smsChanged(_ message: SMSMessage)
    /// The event stream (re)connected: whatever it missed is read again.
    func streamConnected()
    /// A call's audio connected (answered here, or picked up by the other side).
    func callConnected()
    /// The event stream's `favourites` event: the shared list is at `version` now.
    func favouritesChanged(version: Int64)
    /// The event stream's `deleted` event: calls or texts deleted on some phone.
    func deleted(_ event: DeletedEvent)
    /// The event stream's `settings` event: the shared settings are at `version` now.
    func settingsChanged(version: Int64)
    /// The event stream's `transcript` event: a call's transcript changed state.
    func transcriptChanged(_ event: TranscriptEvent)
    /// The event stream's `live_transcript` event: new or changed segments of what is said with
    /// the assistant (contract 4.16).
    func liveTranscriptChanged(_ event: LiveTranscriptEvent)
    /// Calls the event stream, polling or an answer showed (contract 4.16): the `hello` list
    /// (`all`: every active call this phone may see), or one call. The model shows a call the
    /// assistant has ("The assistant is answering").
    func callsSeen(_ views: [CallView], all: Bool)
    /// A push's caller didn't open with this phone's push key (`CallEngine.callerUnopened`),
    /// told at once so the mark can be kept before iOS ends a background launch.
    func callerDidntOpen()
    /// The server presented a TLS key that does not match the pinned SPKI hash.
    func pinMismatch()
    /// The event stream's `whatsapp` event (contract 4.20): ids, a status or typing only.
    func whatsappChanged(_ event: WhatsAppEvent)
}

extension CallEngineListener {
    public func smsChanged(_ message: SMSMessage) {}
    public func streamConnected() {}
    public func callConnected() {}
    public func favouritesChanged(version: Int64) {}
    public func deleted(_ event: DeletedEvent) {}
    public func settingsChanged(version: Int64) {}
    public func transcriptChanged(_ event: TranscriptEvent) {}
    public func liveTranscriptChanged(_ event: LiveTranscriptEvent) {}
    public func callsSeen(_ views: [CallView], all: Bool) {}
    public func callerDidntOpen() {}
    public func pinMismatch() {}
    public func whatsappChanged(_ event: WhatsAppEvent) {}
}

/// Follows the one call Link can have: rings for a VoIP push (or a stream event while
/// the app is open), answers, declines, places and hangs up through the call service,
/// joins over SIP, and keeps CallKit in step (contract 4.2, 4.3, 5, 6).
///
/// Everything runs on the main actor. CallKit's provider actions arrive as `perform…`
/// calls; the app's buttons request the same CallKit transactions, so both paths run
/// the same code.
@MainActor
@Observable
public final class CallEngine {
    public static let joinInbound: TimeInterval = 10
    public static let joinOutbound: TimeInterval = 15
    public static let firstPoll: TimeInterval = 3
    public static let pollEvery: TimeInterval = 2
    public static let hangupGuard: TimeInterval = 3
    public static let finalView: TimeInterval = 2.5
    public static let endShown: TimeInterval = 1.5
    public static let defaultRing: TimeInterval = 45
    public static let placeTries = 3
    public static let stale: TimeInterval = 5
    /// How long a call placed from the keypad waits for Link to take its Transcribe choice before
    /// it joins (the join instructions last 15 s).
    public static let transcribeWait: TimeInterval = 5
    /// How long an answer that couldn't reach the server waits for another of its addresses to
    /// be chosen (`serverUnreachable`) before its second try.
    public static let chooseWait: TimeInterval = 6

    /// The call on screen, or nil.
    public private(set) var call: CallUi?

    /// The app can expose these fixed fields in Console. All general engine logs stay private.
    @ObservationIgnored public var onRingTiming: (@MainActor (_ push: Bool, _ ring: Int, _ outcome: ReportOutcome, _ milliseconds: Int64) -> Void)?
    @ObservationIgnored public weak var listener: CallEngineListener?

    /// Where the engine gets the call service from (nil while not enrolled).
    @ObservationIgnored public var backend: @MainActor () -> CallBackend?
    /// This phone's push key (contract 5.1), read when a push arrives.
    @ObservationIgnored public var pushKey: @MainActor () -> String? = { nil }
    /// Opens the push's sealed caller; nil where there is no AES-GCM (LinkKit on Linux).
    @ObservationIgnored public var callerCipher: CallerCipher? = CallerSeal.system
    /// The contact for a number from the in-memory index of the phone's address book (nil:
    /// none, no access, or the index isn't built yet). Fast: it runs before CallKit's report.
    @ObservationIgnored public var contactFor: @MainActor (String) -> ContactMatch? = { _ in nil }
    /// The contact for a number looked up in the address book itself, off the main thread,
    /// while the index isn't built (a push that launched Link); nil once the index answers.
    @ObservationIgnored public var contactLookup: @MainActor (String) async -> ContactMatch? = { _ in nil }
    /// A push's caller didn't open with this phone's push key (the server's key differs):
    /// the model keeps the mark (`LocalState.pushKeyStale`), asks for a new key at its next
    /// refresh and clears this. Only marked here, in the PushKit path, never a request.
    @ObservationIgnored public var callerUnopened = false
    /// CallKit's Decline sends the first ring to the assistant (Settings › Assistant, while Link
    /// can run it; contract 4.16) instead of declining it.
    @ObservationIgnored public var declineSendsToAssistant: @MainActor () -> Bool = { false }
    /// The first name of the contact with this number, for the assistant's greeting; nil when the
    /// number isn't a contact's (or the contact has none, like a company).
    @ObservationIgnored public var givenNameFor: @MainActor (String) async -> String? = { _ in nil }
    /// The answer to a ringing call couldn't reach the server: the model chooses another of its
    /// addresses (contract 3.1), and the answer's second try goes to the one chosen.
    @ObservationIgnored public var serverUnreachable: @MainActor () async -> Void = {}
    @ObservationIgnored private let sip: SipEngine
    @ObservationIgnored private let system: CallSystem
    @ObservationIgnored private let notices: CallNotices
    @ObservationIgnored private let clock: EngineClock
    @ObservationIgnored private var dedupe: PushDedupe
    @ObservationIgnored private let saveDedupe: @MainActor ([String: Date]) -> Void
    @ObservationIgnored private let log: LinkLogger

    @ObservationIgnored private var view: CallView?
    @ObservationIgnored private var ringTimer: EngineTimer?
    @ObservationIgnored private var pollTimer: EngineTimer?
    @ObservationIgnored private var guardTimer: EngineTimer?
    @ObservationIgnored private var endTimer: EngineTimer?
    @ObservationIgnored private var retryTimer: EngineTimer?
    @ObservationIgnored private var streamRetry: EngineTimer?
    @ObservationIgnored private var streamTask: Task<Void, Never>?
    @ObservationIgnored private var streamGeneration = 0
    @ObservationIgnored private var streamConnected = false
    @ObservationIgnored private var streamBackoff: TimeInterval = 1
    @ObservationIgnored private var foreground = false
    @ObservationIgnored private var pollInFlight = false
    @ObservationIgnored private var isPinMismatch = false
    @ObservationIgnored private var lastOkAt = Date.distantPast
    /// Join instructions for an outgoing call, kept until CallKit performs its start action.
    @ObservationIgnored private var pendingJoin: (callId: String, join: JoinInstructions)?
    /// Calls CallKit already ended through an action: never reported ended again.
    @ObservationIgnored private var endedBySystem: Set<String> = []
    /// CallKit calls that are over: CallKit ended them (an action, a reset, a refused report) or
    /// was told they ended. Nothing more reaches CallKit about them (a caller line, connecting).
    @ObservationIgnored private var systemOver: Set<UUID> = []
    /// The CallKit UUID of the current call when it isn't its id: the ring of a call the
    /// assistant put through (`ScreenedRing`), or a pick-up (a new UUID), each a new CallKit
    /// call, as CallKit may already know the call's own from its first ring.
    @ObservationIgnored private var aliasUUID: (callId: String, uuid: UUID)?
    /// The call this phone picked up, once Link handed it over: from then on a view that gives
    /// it back to the assistant (the join failed) ends the pick-up here.
    @ObservationIgnored private var pickupAccepted: String?
    /// The call this phone answered, once Link took the answer (its join leg is on its way).
    @ObservationIgnored private var answerAccepted: String?
    /// A Transcribe change on its way (contract 4.14): views show it until Link answers.
    @ObservationIgnored private var transcribeWanted: (callId: String, on: Bool)?
    /// Calls whose Transcribe this phone may not change (`404`: an older server): no switch.
    @ObservationIgnored private var transcribeHidden: Set<String> = []
    /// Bumped by every new call on this phone: a ring (also the second ring of a call the
    /// assistant put through), a call placed, a pick-up; each is its own CallKit call. The rule
    /// for every request (answer, decline, the send to the assistant, pick-up, Transcribe,
    /// hang-up, a poll, a read after a refusal, CallKit's report of a ring): it notes the turn
    /// when it is sent, and its reply (an answer, a refusal, a network failure, a view) acts on
    /// the call on screen only while that turn is still current (`still`). A view a reply brings
    /// is passed on either way, and like every view never overrides a newer one (`replied`,
    /// `handleView`, `applyView`).
    @ObservationIgnored private var turn = 0
    /// The newest view of each call the server told this phone about lately (the stream, a
    /// poll), oldest first: a push that arrives after its ring is over here is ended at once.
    @ObservationIgnored private var recentViews: [CallView] = []
    /// Pushes reported and ended at once because the newest view then said their ring was over,
    /// by push key, with that view's version: a newer view that says this phone rings for it
    /// (the stream back after a gap) rings it after all.
    @ObservationIgnored private var heldBack: [String: Int64] = [:]
    /// Bumped by every `hello`: a poll sent before it is older than the stream's list.
    @ObservationIgnored private var hellos = 0
    /// The newest ring of each call seen lately, in its pushes and views (contract 4.2, "Rings"):
    /// a push or view of an older ring came late, and acts on nothing.
    @ObservationIgnored private var newestRings: [String: Int] = [:]
    /// The rings this phone sent to the assistant whose hand-off is on its way, by call id, with
    /// the ring's turn. A failed hand-off declines its own ring, once. A later ring of the call
    /// (the put-through, by push or view, or a pick-up) means that first ring is over at Link,
    /// so the Decline is no longer owed.
    @ObservationIgnored private var declineOwed: [String: Int] = [:]
    /// The number of the ring on screen (contract 4.2, "Rings"), from the push or view it rang
    /// for: 1, or 2 for the put-through. Set with each turn; nil for a call placed or picked up,
    /// and from a server before rings. Answer, Decline and the send to the assistant name it, so
    /// Link never takes them for a newer ring.
    @ObservationIgnored private var ring: Int?
    /// Transcribe changes on their way, for the call on screen: an Answer waits for them.
    @ObservationIgnored private var transcribeSends: (callId: String, tasks: [Task<Void, Never>])?
    @ObservationIgnored private var tasks: [UUID: Task<Void, Never>] = [:]

    public init(
        backend: @escaping @MainActor () -> CallBackend?,
        sip: SipEngine,
        system: CallSystem,
        notices: CallNotices,
        clock: EngineClock,
        dedupe: PushDedupe = PushDedupe(),
        saveDedupe: @escaping @MainActor ([String: Date]) -> Void = { _ in },
        log: @escaping LinkLogger = { _ in }
    ) {
        self.backend = backend
        self.sip = sip
        self.system = system
        self.notices = notices
        self.clock = clock
        self.dedupe = dedupe
        self.saveDedupe = saveDedupe
        self.log = log
        sip.onLegChange = { [weak self] leg in self?.onLeg(leg) }
        sip.onQuality = { [weak self] callId, report in self?.legQuality(callId, report) }
    }

    // MARK: - Entry points: push

    /// A VoIP push. Reports a call to CallKit before `completion` (PushKit's rule), then
    /// rings, or ends it at once when the push is stale, a repeat or unusable.
    public func receivePush(_ parsed: VoIPPushParse, received: ContinuousClock.Instant = .now, completion: @escaping @MainActor () -> Void) {
        let now = clock.now
        switch parsed {
        case .unusable(let uuid):
            log("push unusable; reporting and ending call=\(uuid.uuidString.lowercased())")
            system.reportIncoming(uuid, caller: "Link", handle: nil) { [weak self] outcome in
                if outcome == .shown { self?.system.reportEnded(uuid, reason: .failed) }
                completion()
            }
        case .ok(let push):
            let observation = RingObservation(id: push.callId, ring: push.ring, source: "push", start: received, now: now)
            // Submit only after reportIncoming has run. PushKit never waits for the network.
            defer { sendRing(observation, "received") }
            if let sent = push.sentAt {
                log("push call=\(push.callId) latency_ms=\(Int(now.timeIntervalSince(sent) * 1000))")
            }
            // A screened ring has its own key: the second ring of a call isn't a repeat.
            let first = dedupe.firstTime(push.dedupeKey, now: now)
            if first { saveDedupe(dedupe.snapshot) }
            // A ring older than one this phone knows of the call (the first ring's push, late,
            // after the put-through): reported, as PushKit demands, and ended at once. Nothing else.
            if let ring = push.ring, let newest = newestRings[push.callId], ring < newest {
                log("push call=\(push.callId) ring \(ring) is older than ring \(newest); not rung")
                reportOldRing(push, completion: completion)
                sendRing(observation, "skipped")
                return
            }
            noteRing(push.callId, push.ring)
            // A put-through: the first ring is over at Link, also when this push doesn't ring here.
            if push.screened { declineOwed[push.callId] = nil }
            // The stream may have said already that this ring is over (the server sent the call
            // to the assistant, the put-through ended, another phone took it): PushKit still
            // wants the report, and it changes nothing else.
            let latest = latestView(push.callId)
            let stale = latest.map { VoIPPushPolicy.ringOver($0, screened: push.screened) } == true
            // The put-through of a call this phone is picking up, or still shows as its first
            // ring: that gives way to it, and it rings as its own CallKit call.
            if push.screened, first, !stale {
                pickupGivesWay(push.callId)
                firstRingGivesWay(push.callId)
            }
            let live = call.flatMap { $0.isLive ? $0 : nil }
            let action = VoIPPushPolicy.decide(
                push, firstTime: first, currentCallId: live?.callId, lineBusy: live != nil,
                enrolled: backend() != nil, now: now, latest: latest
            )
            let uuid = push.uuid
            if push.screened { log("push call=\(push.callId) screened") }
            switch action {
            case .ring:
                // The caller from the push, opened here without any network request: iOS
                // decides at this report whether a Focus lets the call ring (contract 5.1).
                startIncoming(push.callId, expiresAt: push.expiresAt, caller: openCaller(push), screened: push.screened, ring: push.ring)
                let shown = call
                let turn = self.turn
                system.reportIncoming(uuid, caller: shown?.systemTitle ?? "Link", handle: shown?.number) { [weak self] outcome in
                    let elapsed = received.duration(to: .now)
                    self?.reported(outcome, uuid: uuid, callId: push.callId, turn: turn)
                    completion()
                    self?.logRing(elapsed, observation, outcome)
                }
            case .alreadyShown:
                // The call on screen: reported again under its own CallKit UUID, which CallKit
                // knows already. The push of the ring a view rang gives it its number, if the view
                // had none.
                if let ui = call, push.screened == ui.screened { takeRing(push.ring, for: ui) }
                let existing = systemUUID(push.callId) ?? uuid
                system.reportIncoming(existing, caller: call?.systemTitle ?? "Link", handle: call?.number) { [weak self] outcome in
                    completion()
                    self?.sendRing(observation, outcome.rawValue)
                }
            case .reportAndEnd(let reason):
                log("push call=\(push.callId) not rung (\(reason.rawValue))")
                // Held back for a view this phone had: never for good. A newer view that says the
                // ring is on rings it; without the stream, the call is read once to find out.
                if first, stale, let v = latest {
                    if heldBack.count >= 8 { heldBack.removeAll() }
                    heldBack[push.dedupeKey] = v.version
                    if !streamConnected { spawn { await self.recheck(push.callId) } }
                }
                // Never the live call on screen (that is `alreadyShown`).
                reportOver(uuid, reason: reason, completion: completion)
                sendRing(observation, push.expiresAt <= now ? "expired" : "skipped")
            }
        }
    }

    /// Reports a push whose ring is over here and ends it at once: PushKit wants the report.
    /// CallKit's answer can come late, after a newer view rang that same CallKit id (a push held
    /// back, `heldBack`): the CallKit call is that ring's then, so it isn't ended.
    private func reportOver(_ uuid: UUID, reason: SystemEndReason, completion: @escaping @MainActor () -> Void) {
        systemOver.insert(uuid)
        let turn = self.turn
        system.reportIncoming(uuid, caller: "Link", handle: nil) { [weak self] outcome in
            if outcome == .shown { self?.overShown(uuid, reason: reason, turn: turn) }
            completion()
        }
    }

    /// CallKit shows the call of a push reported on `turn` to be ended at once.
    private func overShown(_ uuid: UUID, reason: SystemEndReason, turn: Int) {
        guard let ui = laterRing(using: uuid, since: turn) else {
            system.reportEnded(uuid, reason: reason)
            return
        }
        // The ring's own report found this call in CallKit (`callUUIDAlreadyExists`): it gets the
        // ring's caller line, and SIP gets ready, as for a ring CallKit shows.
        log("call=\(ui.callId) rings in the CallKit call of a push held back")
        updateSystem(ui)
        if ui.phase == .ringing, let b = backend() { sip.warmUp(b.sip) }
    }

    /// The live call on screen when a later turn than `turn` uses the CallKit id `uuid`: a push
    /// held back, then rung for a newer view.
    private func laterRing(using uuid: UUID, since turn: Int) -> CallUi? {
        guard turn != self.turn, let ui = call, ui.isLive, systemUUID(ui.callId) == uuid else { return nil }
        return ui
    }

    /// The push of a ring older than one this phone knows: reported under its own CallKit id and
    /// ended. Should a later ring on screen use that id (a third ring would, as the put-through's
    /// id is the same for every put-through), it is only reported again, as CallKit has it.
    private func reportOldRing(_ push: VoIPPush, completion: @escaping @MainActor () -> Void) {
        if let ui = call, ui.isLive, systemUUID(ui.callId) == push.uuid {
            system.reportIncoming(push.uuid, caller: ui.systemTitle, handle: ui.number) { _ in completion() }
            return
        }
        reportOver(push.uuid, reason: .answeredElsewhere, completion: completion)
    }

    /// The number of the ring on screen `ui`, from a second source of that same ring (its view, or
    /// its push), when the first had none: Answer and Decline name it.
    private func takeRing(_ number: Int?, for ui: CallUi) {
        guard ring == nil, let number, ui.isLive, ui.isIncoming, !ui.pickup else { return }
        ring = number
    }

    /// Notes a ring of a call this phone saw, in a push or a view.
    private func noteRing(_ callId: String, _ ring: Int?) {
        guard let ring, ring > newestRings[callId] ?? 0 else { return }
        // Only a few calls matter: the one on screen stays.
        if newestRings.count >= 16 { newestRings = newestRings.filter { $0.key == call?.callId } }
        newestRings[callId] = ring
    }

    /// A view of a ring older than one this phone knows of the call: it came late. Never an
    /// ended view: an end is for the whole call, whatever ring it names (after a restart Link
    /// names the ring it had saved, maybe the first).
    private func olderRing(_ v: CallView) -> Bool {
        guard v.stateValue != .ended, let ring = v.ring, let newest = newestRings[v.callId] else { return false }
        return ring < newest
    }

    /// The assistant put the caller through while this phone's pick-up of the call was still on its
    /// way to Link (not taken yet): Link refuses that pick-up now, as during the screened ring the
    /// phones answer the ring instead (contract 4.16). The pick-up's CallKit call ends quietly, so
    /// the put-through rings here like any screened ring, under its own CallKit id; the pick-up's
    /// answer, when it comes, changes nothing (`turn`).
    private func pickupGivesWay(_ callId: String) {
        guard let ui = current(callId), ui.pickup, ui.phase == .answering, pickupAccepted != callId else { return }
        log("pickup call=\(callId) gives way to the put-through")
        if !endedBySystem.contains(callId), let uuid = systemUUID(callId) { endInCallKit(uuid, .remoteEnded) }
        cancelTimers()
        pendingJoin = nil
        if transcribeWanted?.callId == callId { transcribeWanted = nil }
        update {
            $0.phase = .ended
            $0.end = CallEnd(ReceptionistRules.couldntPickUp, ReceptionistRules.puttingThrough)
        }
    }

    /// The put-through of the call this phone still shows as its first ring, or answers there
    /// before Link took the answer (it missed that the assistant had the call): that ring is over,
    /// quietly, as when the stream says so first. The put-through then rings as a ring of its own:
    /// its own turn and CallKit call, so nothing meant for the first ring (a late End or Answer on
    /// CallKit's screen, a reply) acts on it.
    private func firstRingGivesWay(_ callId: String) {
        guard let ui = current(callId), ui.isLive, ui.isIncoming, !ui.screened, !ui.pickup,
              ui.phase == .ringing || (ui.phase == .answering && answerAccepted != callId) else { return }
        log("first ring call=\(callId) gives way to the put-through")
        finish(CallRules.assistantAnswered, report: .answeredElsewhere)
    }

    private struct RingObservation {
        let id: String
        let ring: Int?
        let source: String
        let start: ContinuousClock.Instant
        let receivedAtMs: Int64

        init(id: String, ring: Int?, source: String, start: ContinuousClock.Instant, now: Date) {
            self.id = id
            self.ring = ring
            self.source = source
            self.start = start
            receivedAtMs = Int64(now.timeIntervalSince1970 * 1000) - Self.milliseconds(start.duration(to: .now))
        }

        static func milliseconds(_ elapsed: Duration) -> Int64 {
            let parts = elapsed.components
            return max(0, parts.seconds * 1000 + parts.attoseconds / 1_000_000_000_000_000)
        }
    }

    private func sendRing(_ o: RingObservation, _ event: String, elapsedMs: Int64? = nil) {
        guard let ring = o.ring, let b = backend() else { return }
        let ms = elapsedMs ?? RingObservation.milliseconds(o.start.duration(to: .now))
        let report = RingReport(ring: ring, source: o.source, event: event, receivedAtMs: o.receivedAtMs,
                                elapsedMs: event == "received" ? 0 : min(ms, 300_000))
        spawn { try? await b.reportRing(o.id, report) }
    }

    private func logRing(_ elapsed: Duration, _ o: RingObservation, _ outcome: ReportOutcome) {
        let ms = RingObservation.milliseconds(elapsed)
        onRingTiming?(o.source == "push", o.ring ?? 0, outcome, ms)
        sendRing(o, outcome.rawValue, elapsedMs: ms)
    }

    /// CallKit's answer to the report of the ring of `turn`, under that ring's own CallKit `uuid`.
    /// It can come late, after the ring gave way to the put-through of the same call (a turn and
    /// CallKit call of its own): then it is about that earlier ring only, and the ring on screen
    /// carries on.
    private func reported(_ outcome: ReportOutcome, uuid: UUID, callId: String, turn: Int) {
        switch outcome {
        case .shown:
            // SIP gets ready while the person decides, so an answer joins at once. Not for a call
            // that ended meanwhile.
            guard turn == self.turn, let ui = current(callId), ui.phase == .ringing, let b = backend() else { return }
            sip.warmUp(b.sip)
        case .refused, .doNotDisturb, .blocked:
            // CallKit wouldn't show the call (Do Not Disturb, a blocked caller): stop following it
            // on this phone without telling the server, so the other phone keeps ringing. That
            // CallKit call is over, unless a later ring on screen uses its id now.
            if laterRing(using: uuid, since: turn) == nil { systemOver.insert(uuid) }
            guard turn == self.turn else {
                log("CallKit refused an earlier ring of call=\(callId); the call on screen carries on")
                return
            }
            guard current(callId)?.phase == .ringing else { return }
            log("CallKit refused call=\(callId)")
            endedBySystem.insert(callId)
            finish(CallEnd("Missed call", "Not shown by iOS", missed: false), report: nil)
        case .alreadyExists:
            break
        }
    }

    /// The push's caller, or nil when it has none or it doesn't open with this phone's key
    /// (then the call shows "Link" until the stream says who it is, as before push keys).
    private func openCaller(_ push: VoIPPush) -> CallerSeal.Opened? {
        guard let sealed = push.caller else { return nil }
        guard let key = pushKey(), let cipher = callerCipher else {
            log("push call=\(push.callId) caller not opened (no push key)")
            return nil
        }
        guard let opened = CallerSeal.open(sealed, callId: push.callId, pushKey: key, cipher: cipher) else {
            log("push call=\(push.callId) caller didn't open")
            callerUnopened = true
            listener?.callerDidntOpen()
            return nil
        }
        return opened
    }

    /// The contacts changed: the call on screen shows the name they give now.
    public func contactsChanged() {
        guard let ui = call, let number = ui.number else { return }
        let contact = contactFor(number)
        guard contact != ui.contact else { return }
        update { $0.contact = contact }
        if ui.isLive, let now = call { updateSystem(now) }
    }

    /// Adds push dedupe entries that could only be read late (`LinkModel.reloadLocalState`)
    /// to the ones handled since launch, and saves the union.
    public func mergeDedupe(_ entries: [String: Date]) {
        var all = entries
        for (key, at) in dedupe.snapshot { all[key] = at }
        dedupe.restore(all, now: clock.now)
        saveDedupe(dedupe.snapshot)
    }

    // MARK: - Entry points: the app's buttons

    public func answer() {
        guard let ui = call, ui.phase == .ringing, let uuid = systemUUID(ui.callId) else { return }
        spawn {
            if !(await self.system.requestAnswer(uuid)) { _ = await self.performAnswer(uuid) }
        }
    }

    /// Decline while ringing, hang up otherwise.
    public func end() {
        guard let ui = call, ui.isLive else { return }
        guard let uuid = systemUUID(ui.callId) else {
            // An outgoing call still waiting for its server id: CallKit doesn't know it yet.
            finish(ended(ui), report: nil)
            return
        }
        spawn {
            // CallKit refused the End (it doesn't know the call yet: a start on its way): ended
            // here, and CallKit is told so (`endInCallKit`), now or once the start comes.
            if !(await self.system.requestEnd(uuid)) { self.endCall(uuid, byCallKit: false) }
        }
    }

    public func setMuted(_ muted: Bool) {
        guard let ui = call, ui.phase == .connected || ui.phase == .answering || ui.phase == .calling,
              let uuid = systemUUID(ui.callId) else { return }
        spawn {
            if !(await self.system.requestMute(uuid, muted: muted)) { self.performMute(uuid, muted: muted) }
        }
    }

    public func sendDtmf(_ digit: Character) {
        guard Self.isValidDtmf(digit), let ui = call, ui.phase == .connected, let uuid = systemUUID(ui.callId) else { return }
        spawn {
            if !(await self.system.requestDtmf(uuid, digits: String(digit))) { self.performDtmf(uuid, digits: String(digit)) }
        }
    }

    public func selectRoute(_ routeId: String) {
        guard call?.isLive == true else { return }
        sip.selectRoute(routeId)
    }

    /// The event stream also runs while the app is on screen (contract 6).
    public func setForeground(_ onScreen: Bool) {
        foreground = onScreen
        if onScreen {
            isPinMismatch = false
            ensureStream()
        } else {
            maybeStopStream()
        }
    }

    /// Retries the event stream after a transient TLS pin mismatch (e.g. from Settings › Check connection).
    public func retryStream() {
        isPinMismatch = false
        if wantStream { ensureStream() }
    }

    /// The server's address may change now (contract 3.1): no call, or a ring this phone hasn't
    /// answered yet (nothing of it is at the server's address but the stream and its requests,
    /// which can't reach it when it is moved). Never once an answer, a pick-up or a placed
    /// call is on its way or connected.
    public var serverMayMove: Bool {
        guard let ui = call, ui.isLive else { return true }
        guard ui.isIncoming, !ui.pickup, answerAccepted != ui.callId, pickupAccepted != ui.callId, sip.leg?.isOver != false else { return false }
        return ui.phase == .ringing || ui.phase == .answering
    }

    /// The model chose another address of the server while a ring that may move
    /// (`serverMayMove`) couldn't reach the one in use: the event stream starts again at the new
    /// address, and what it knows of the call stays. Its requests from now on go there too.
    public func ringServerChanged() {
        guard call?.isLive == true, serverMayMove else { return serverChanged() }
        streamGeneration += 1
        streamTask?.cancel()
        streamTask = nil
        streamRetry?.cancel()
        streamConnected = false
        streamBackoff = 1
        isPinMismatch = false
        ensureStream()
    }

    /// The server's address changed (Settings › Server address, or chosen by the model): the
    /// event stream, which keeps the backend it opened with, starts again at the new address.
    /// Never during a call (the model doesn't switch then): a live call keeps its stream. A ring
    /// that moves uses `ringServerChanged`.
    public func serverChanged() {
        guard call?.isLive != true else { return }
        streamGeneration += 1
        streamTask?.cancel()
        streamTask = nil
        streamRetry?.cancel()
        streamConnected = false
        streamBackoff = 1
        isPinMismatch = false
        recentViews.removeAll()
        heldBack.removeAll()
        newestRings.removeAll()
        if wantStream { ensureStream() }
    }

    /// Sign-out: stops the event stream and ends any live call and SIP leg.
    public func signedOut() {
        isPinMismatch = false
        foreground = false
        streamGeneration += 1
        streamTask?.cancel()
        streamTask = nil
        streamRetry?.cancel()
        streamConnected = false
        recentViews.removeAll()
        heldBack.removeAll()
        newestRings.removeAll()
        if call?.isLive == true {
            finish(CallEnd("This phone was signed out"), report: .failed)
        } else {
            cancelTimers()
            pendingJoin = nil
            endedBySystem.removeAll()
            aliasUUID = nil
            pickupAccepted = nil
            answerAccepted = nil
            transcribeWanted = nil
            transcribeSends = nil
            transcribeHidden.removeAll()
            view = nil
            if call != nil {
                call = nil
                sip.reset()
            }
        }
    }

    /// Checks `raw` locally and, if allowed, starts placing the call. Returns the
    /// refusal to show under the number, or nil when the call is on its way.
    /// `transcribe`: the dialer's Transcribe choice, sent once Link made the call, before it
    /// joins, when it differs from Link's default (contract 4.3, 4.14); nil leaves the default.
    @discardableResult
    public func place(_ raw: String, transcribe: Bool? = nil) -> String? {
        let e164: String
        switch NumberRules.normalizeOutbound(raw) {
        case .refused(let reason): return reason.message
        case .allowed(let n): e164 = n
        }
        if call?.isLive == true { return "Another call is using the line." }
        guard let b = backend() else { return "This phone isn't enrolled." }
        let localId = "local-" + UUID().uuidString.lowercased()
        cancelTimers()
        flushPendingEnded()
        nextTurn()
        ring = nil
        view = nil
        aliasUUID = nil
        call = CallUi(callId: localId, direction: .outbound, phase: .calling, number: e164, contact: contactFor(e164), numberLoaded: true)
        log("placing to=\(Redact.number(e164))")
        let key = UUID().uuidString.lowercased()
        spawn { await self.doPlace(raw: raw, e164: e164, localId: localId, key: key, attempt: 1, transcribe: transcribe) }
        return nil
    }

    /// "Pick up" on the view of a call the assistant has (contract 4.16): CallKit starts it as
    /// an outgoing call, Link hands it over (`POST …/pickup`), and it joins like an answered
    /// call. `v`: the call's latest view, the floor for the views that follow. Returns why it
    /// can't start, or nil.
    @discardableResult
    public func pickUp(_ v: CallView) -> String? {
        if call?.isLive == true { return "Another call is using the line." }
        guard let b = backend() else { return "This phone isn't enrolled." }
        guard UUID(uuidString: v.callId) != nil else { return ReceptionistRules.couldntPickUp }
        cancelTimers()
        flushPendingEnded()
        nextTurn()
        ring = nil
        declineOwed[v.callId] = nil
        let uuid = UUID()
        aliasUUID = (callId: v.callId, uuid: uuid)
        pickupAccepted = nil
        view = v
        var ui = CallUi(callId: v.callId, direction: .inbound, phase: .answering, numberLoaded: true, pickup: true)
        switch Self.caller(of: v) {
        case .number(let number):
            ui.number = number
            ui.contact = contactFor(number)
        case .withheld:
            ui.withheld = true
        case .unknown:
            break
        }
        if let t = v.transcribe, !transcribeHidden.contains(v.callId) { ui.transcribe = t }
        ui.suspectedSpam = v.suspectedSpam || latestView(v.callId)?.suspectedSpam == true
        call = ui
        log("picking up call=\(v.callId)")
        ensureStream()
        startPolling(v.callId)
        let turn = self.turn
        spawn { await self.doPickup(v.callId, uuid: uuid, turn: turn, backend: b) }
        return nil
    }

    /// The incoming and in-call screens' Transcribe switch (contract 4.14): shown at once, sent
    /// at once. On can be asked for at any time; off only before Link records the call.
    public func setTranscribe(_ on: Bool) {
        guard let ui = call, !ui.callId.hasPrefix("local-"), ui.transcribe != on, TranscribeRules.allowed(on, ui), let b = backend() else { return }
        let id = ui.callId
        let turn = self.turn
        transcribeWanted = (id, on)
        update {
            $0.transcribe = on
            $0.transcribeError = nil
        }
        let task = spawn { await self.sendTranscribe(id, on: on, turn: turn, backend: b) }
        let earlier = transcribeSends?.callId == id ? transcribeSends?.tasks ?? [] : []
        transcribeSends = (id, earlier + [task])
    }

    // MARK: - CallKit provider actions

    /// `CXAnswerCallAction`, resolved within CallKit's deadline whatever the network does:
    /// `performAnswer`'s result, or at `deadline` (CallKit's `timeoutDate` less a margin) what the
    /// engine does then: still answering this call is fulfilled (the answer goes on, and ends the
    /// call when it fails), anything else fails. `resolve` runs once.
    public func answerAction(_ uuid: UUID, deadline: Date, resolve: @escaping @MainActor (Bool) -> Void) {
        let once = Resolved(resolve)
        let timer = clock.schedule(after: max(0, deadline.timeIntervalSince(clock.now))) { [weak self] in
            guard !once.done else { return }
            let answering = self?.answering(uuid) == true
            self?.log("answer action resolved at its deadline: \(answering ? "fulfilled" : "failed")")
            once.resolve(answering)
        }
        spawn {
            let ok = await self.performAnswer(uuid)
            timer.cancel()
            once.resolve(ok)
        }
    }

    /// The engine is answering the CallKit call `uuid` (its answer is on its way to Link).
    private func answering(_ uuid: UUID) -> Bool {
        guard let id = callId(of: uuid), let ui = current(id) else { return false }
        return ui.phase == .answering && !ui.pickup
    }

    /// `CXAnswerCallAction`. True: fulfil (the join leg is on its way); false: fail.
    public func performAnswer(_ uuid: UUID) async -> Bool {
        guard let id = callId(of: uuid), let ui = current(id), ui.phase == .ringing, let first = backend() else { return false }
        // The server's address the answer goes to: another one for the second try when the
        // first couldn't reach it and the model chose another (`serverUnreachable`).
        var target = first
        let turn = self.turn
        // The ring answered, also when it is tried again: never a newer one, never none.
        let ring = self.ring
        update { $0.phase = .answering }
        // A Transcribe change on its way reaches Link first, so the call never connects while the
        // switch shows what Link doesn't have (off on screen, Link recording). Link not answering
        // it in `transcribeWait` lets the answer go on; the switch then shows what Link has.
        if let sends = transcribeSends, sends.callId == id, !sends.tasks.isEmpty {
            let wanted = transcribeWanted
            let answered = await within(Self.transcribeWait) { for t in sends.tasks { await t.value } }
            guard still(turn, id), current(id)?.phase == .answering else { return false }
            if !answered, let wanted, wanted.callId == id, transcribeWanted?.on == wanted.on {
                log("transcribe call=\(id) no answer before the answer")
                transcribeWanted = nil
                notMade(id, on: wanted.on)
            }
        }
        for round in 1...2 {
            let b = target
            do {
                let r = try await b.answer(id, ring: ring)
                if still(turn, id) { reachable(true) }
                replied(r.call, turn: turn)
                guard still(turn, id), current(id)?.phase == .answering else {
                    // Over here meanwhile: Link gave the call to this phone anyway, so it is hung
                    // up, unless this call is on screen again in a later turn (a pick-up, the
                    // put-through's ring), which a hang-up would end.
                    if r.call.stateValue != .ended, turn == self.turn || call?.callId != id {
                        spawn { _ = try? await b.hangup(id) }
                    }
                    return false
                }
                guard let join = r.join else {
                    finish(CallEnd("Couldn't connect the call"), report: .failed)
                    return false
                }
                answerAccepted = id
                ringTimer?.cancel()
                log("answered call=\(id); joining")
                joinLeg(b, extension: join.extension, callId: id, within: Self.joinInbound)
                return true
            } catch let e as APIError {
                // Ended here meanwhile, or another turn: the refusal is about that ring only.
                guard still(turn, id) else { return false }
                if e.httpStatus == 401 {
                    unauthorized()
                    return false
                }
                switch e.code {
                case "call_answered_elsewhere": finish(CallRules.answeredElsewhere, report: .answeredElsewhere)
                case "call_ended": finish(CallRules.missed(nil), report: .remoteEnded)
                case "call_declined": finish(CallEnd("Declined"), report: .declinedElsewhere)
                case "invalid_call_state":
                    await readAfterAnswerRefusal(id, turn: turn, backend: b)
                    guard still(turn, id), current(id)?.phase == .answering else { return false }
                    finish(CallEnd("Couldn't connect the call"), report: .failed)
                default: finish(CallEnd("Couldn't connect the call"), report: .failed)
                }
                return false
            } catch {
                // Ended meanwhile (a view said Link took the call), or another ring now: no
                // retry, no error, and nothing about the line (the ring on screen may reach Link).
                guard still(turn, id), current(id)?.phase == .answering else { return false }
                if error.isPinMismatch {
                    handlePinMismatch()
                    finish(CallEnd("Couldn't answer", "The Link server's key changed"), report: .failed)
                    return false
                }
                reachable(false)
                log("answer call=\(id) attempt \(round) failed: network")
                if round == 1 {
                    // Another address of the server may answer (away from home, Tailscale): the
                    // second try goes to the one chosen, waiting for the choice a short while.
                    let tried = b.sip.host
                    if backend()?.sip.host == tried {
                        let choose = serverUnreachable
                        _ = await within(Self.chooseWait) { await choose() }
                        guard still(turn, id), current(id)?.phase == .answering else { return false }
                    }
                    if let moved = backend(), moved.sip.host != tried {
                        log("answer call=\(id) tried again at the server's other address")
                        target = moved
                    }
                }
            }
        }
        finish(CallEnd("Couldn't answer", "The Link server is out of reach"), report: .failed)
        return false
    }

    /// The assistant may have reserved this ring while Asterisk confirms pickup.
    /// Give the stream a moment, then re-read once within the same timeout.
    /// Never repeat Answer or act on a later ring.
    private func readAfterAnswerRefusal(_ id: String, turn: Int, backend b: CallBackend) async {
        let deadline = ProcessInfo.processInfo.systemUptime + Self.finalView
        guard let first = try? await withTimeout(Self.finalView, { try await b.call(id) }) else { return }
        replied(first, turn: turn)
        guard first.stateValue == .ringing, first.deviceValue == .ringing,
              still(turn, id), current(id)?.phase == .answering,
              deadline - ProcessInfo.processInfo.systemUptime > 0.2 else { return }
        try? await Task.sleep(nanoseconds: 200_000_000)
        let remaining = deadline - ProcessInfo.processInfo.systemUptime
        guard remaining > 0, !Task.isCancelled, still(turn, id), current(id)?.phase == .answering,
              let next = try? await withTimeout(remaining, { try await b.call(id) }) else { return }
        replied(next, turn: turn)
    }

    /// `CXEndCallAction`: decline while ringing, hang up otherwise. Always fulfilled.
    public func performEnd(_ uuid: UUID) { endCall(uuid, byCallKit: true) }

    /// End or Decline: CallKit's action, or the app's button when CallKit refused it (CallKit
    /// doesn't know the call yet, so it is told once ended here).
    private func endCall(_ uuid: UUID, byCallKit: Bool) {
        if byCallKit { systemOver.insert(uuid) }
        guard let id = callId(of: uuid) else {
            log("CallKit ended an earlier ring; the call on screen carries on")
            return
        }
        defer { if !byCallKit, current(id)?.phase == .ended { endInCallKit(uuid, .remoteEnded) } }
        if byCallKit { endedBySystem.insert(id) }
        guard let ui = current(id), ui.isLive else { return }
        // CallKit's own End (its screen, a headset, Siri, iOS) tells apart from Link's.
        if byCallKit { log("CallKit ended call=\(id) while \(ui.phase.rawValue)") }
        if ui.phase == .ringing {
            // Decline sends the first ring to the assistant when this phone says so (Settings ›
            // Assistant). CallKit's action is fulfilled at once; the request follows, and any
            // failure declines as before. The screened ring's Decline is always a decline.
            if ui.serverReachable, !ui.screened, declineSendsToAssistant(), let b = backend() {
                finish(CallEnd(ReceptionistRules.sent, ReceptionistRules.answeredLine), report: nil)
                let turn = self.turn, ring = self.ring
                declineOwed[id] = turn
                spawn { await self.sendToAssistant(id, number: ui.number, ring: ring, turn: turn, backend: b) }
                return
            }
            // Out of reach, Silence only stops this phone ringing without notifying the server.
            finish(ui.serverReachable ? CallEnd("Declined") : CallEnd("Silenced"), report: nil)
            let ring = self.ring
            if ui.serverReachable, let b = backend() { spawn { await self.sendDecline(id, ring: ring, backend: b) } }
            return
        }
        hangupLive(ui)
    }

    /// `CXStartCallAction` for a call `place` asked CallKit to start.
    public func performStart(_ uuid: UUID) -> Bool {
        guard let id = callId(of: uuid) else { return false }
        // A pick-up from the assistant: CallKit has it now; the join follows Link's hand-over.
        if let ui = current(id), ui.pickup, ui.phase == .answering, !systemOver.contains(uuid) {
            system.reportOutgoingConnecting(uuid)
            return true
        }
        guard let ui = current(id), ui.phase == .calling, let b = backend(), !systemOver.contains(uuid),
              let pending = pendingJoin, pending.callId == id else { return false }
        pendingJoin = nil
        system.reportOutgoingConnecting(uuid)
        joinLeg(b, extension: pending.join.extension, callId: id, within: Self.joinOutbound)
        return true
    }

    /// `CXSetMutedCallAction`.
    public func performMute(_ uuid: UUID, muted: Bool) {
        guard let id = callId(of: uuid), let ui = current(id), ui.isLive else { return }
        sip.setMuted(muted)
        if ui.muted != muted { update { $0.muted = muted } }
    }

    /// `CXPlayDTMFCallAction`.
    public func performDtmf(_ uuid: UUID, digits: String) {
        let filtered = String(digits.filter(Self.isValidDtmf))
        guard !filtered.isEmpty, let id = callId(of: uuid), let ui = current(id), ui.phase == .connected else { return }
        sip.sendDtmf(filtered)
        update { $0.dtmf = String(($0.dtmf + filtered).suffix(24)) }
    }

    private static func isValidDtmf(_ c: Character) -> Bool {
        ("0"..."9").contains(c) || c == "*" || c == "#"
    }

    /// `provider(_:didActivate:)` / `didDeactivate`.
    public func audioSession(active: Bool) { sip.audioSession(active: active) }

    /// `providerDidReset`: CallKit dropped every call.
    public func systemReset() {
        guard let ui = call, ui.isLive else { return }
        log("CallKit reset; ending call=\(ui.callId)")
        endedBySystem.insert(ui.callId)
        if let uuid = systemUUID(ui.callId) { systemOver.insert(uuid) }
        if ui.phase == .ringing {
            finish(CallEnd("Call ended"), report: nil)
        } else {
            if !Self.backToAssistant(ui) { serverHangup(ui.callId) }
            finish(ended(ui), report: nil)
        }
    }

    // MARK: - Incoming

    private func startIncoming(_ callId: String, expiresAt: Date, caller: CallerSeal.Opened? = nil, screened: Bool = false, ring: Int? = nil) {
        cancelTimers()
        flushPendingEnded()
        nextTurn()
        self.ring = ring
        declineOwed[callId] = nil
        // The same call ringing again (the assistant's put-through): the last view seen stays
        // as the floor, so a first-ring poll still in flight (older, `device: assistant`)
        // can't end the new ring.
        if view?.callId != callId { view = nil }
        if screened, let id = UUID(uuidString: callId) {
            aliasUUID = (callId: callId, uuid: ScreenedRing.uuid(id))
        } else {
            aliasUUID = nil
        }
        var ui = CallUi(callId: callId, direction: .inbound, phase: .ringing, screened: screened)
        // Only what is in memory before CallKit's report: a lookup in the address book
        // follows it (`contact(for:callId:)`).
        switch caller {
        case .number(let number)?:
            ui.number = number
            ui.numberLoaded = true
            ui.contact = contact(for: number, callId: callId)
        case .withheld?:
            ui.withheld = true
            ui.numberLoaded = true
        case .unknown?:
            ui.numberLoaded = true
        case nil:
            break
        }
        if latestView(callId)?.suspectedSpam == true { ui.suspectedSpam = true }
        call = ui
        log("ringing call=\(callId)\(caller == nil ? "" : " caller=\(Redact.number(ui.number))")\(screened ? " screened" : "")")
        scheduleRingTimeout(callId, at: expiresAt)
        ensureStream()
        startPolling(callId)
    }

    /// The ring's deadline: a missed call, or for a screened ring the call going back to the
    /// assistant (quietly: it takes a message).
    private func scheduleRingTimeout(_ callId: String, at expiresAt: Date) {
        ringTimer?.cancel()
        ringTimer = clock.schedule(after: max(0, expiresAt.timeIntervalSince(clock.now))) { [weak self] in
            guard let self, let ui = self.current(callId), ui.phase == .ringing else { return }
            if ui.screened {
                self.finish(CallRules.assistantBack, report: .answeredElsewhere)
            } else {
                self.finish(CallRules.ringTimeout, report: .unanswered)
            }
        }
    }

    /// The CallKit UUID of a call: its id, or the screened ring's or the pick-up's own.
    private func systemUUID(_ callId: String) -> UUID? {
        if let s = aliasUUID, s.callId == callId { return s.uuid }
        return UUID(uuidString: callId)
    }

    /// The call id of a CallKit UUID (`systemUUID` the other way). Nil for the call's own UUID
    /// while it has another CallKit call now (the put-through's ring, a pick-up): a late action
    /// for its earlier ring never acts on the ring or pick-up on screen.
    private func callId(of uuid: UUID) -> String? {
        if let s = aliasUUID, s.uuid == uuid { return s.callId }
        let id = uuid.uuidString.lowercased()
        if let s = aliasUUID, s.callId == id { return nil }
        return id
    }

    /// The contact for a call's number from the index, at once. Without the index (a push
    /// that launched Link) the address book is asked off the main thread, after this returns
    /// and so after CallKit's report; a name found then is shown and given to CallKit.
    private func contact(for number: String, callId: String) -> ContactMatch? {
        if let match = contactFor(number) { return match }
        spawn {
            guard let match = await self.contactLookup(number),
                  let ui = self.current(callId), ui.isLive, ui.number == number, ui.contact != match
            else { return }
            self.update { $0.contact = match }
            if let now = self.call { self.updateSystem(now) }
        }
        return nil
    }

    /// What the stream's view says about the caller, as `applyView` reads it: the number,
    /// withheld (restricted), or unknown (unavailable, or no number for another reason).
    static func caller(of v: CallView) -> CallerSeal.Opened {
        if let number = v.remote.shownNumber { return .number(number) }
        return v.remote.presentationValue == .restricted ? .withheld : .unknown
    }

    // MARK: - The assistant (contract 4.16)

    /// Decline sent the ring to the assistant: with the contact's first name when the number is
    /// a contact's. Refused (no assistant: `503 assistant_unavailable`), another error or no
    /// answer: that ring is declined as before, once, unless a later ring of the call came
    /// (`declineOwed`) or the call has moved on meanwhile (`movedOn`).
    /// `ring`: the ring Decline was pressed on, named in the send and in the Decline after it. A
    /// `409 invalid_call_state` for that ring means it is over at Link: nothing is declined.
    private func sendToAssistant(_ id: String, number: String?, ring: Int?, turn: Int, backend b: CallBackend) async {
        // However the hand-off ends, its ring owes no Decline after it.
        defer { if declineOwed[id] == turn { declineOwed[id] = nil } }
        var name: String?
        if let number { name = ReceptionistRules.firstName(await givenNameFor(number)) }
        do {
            let r = try await b.sendToAssistant(id, firstName: name, ring: ring)
            reachable(true)
            log("sent call=\(id) to the assistant name=\(name != nil)")
            replied(r.call, turn: turn)
            return
        } catch let e as APIError {
            if e.httpStatus == 401 {
                unauthorized()
                return
            }
            log("assistant refused call=\(id) status=\(e.httpStatus) code=\(e.code)")
            if ring != nil, e.code == "invalid_call_state" {
                log("assistant call=\(id) ring \(ring ?? 0) is over; not declining")
                await staleRing(id)
                return
            }
        } catch {
            if error.isPinMismatch {
                handlePinMismatch()
                return
            }
            log("assistant call=\(id) not reached")
        }
        guard declineOwed[id] == turn, !movedOn(id) else {
            log("assistant call=\(id) moved on meanwhile; not declining")
            return
        }
        declineOwed[id] = nil
        log("declining call=\(id)")
        // The ended screen, while it shows, says what happened instead.
        if turn == self.turn, let ui = call, ui.callId == id, ui.phase == .ended, ui.end?.title == ReceptionistRules.sent {
            update { $0.end = CallEnd("Declined") }
        }
        await sendDecline(id, ring: ring, backend: b)
    }

    /// Declines the ring `ring` of the call `id`. The answer is ignored, unless Link refuses it as
    /// that ring is over (`staleRing`).
    private func sendDecline(_ id: String, ring: Int?, backend b: CallBackend) async {
        do {
            _ = try await b.decline(id, ring: ring)
        } catch let e as APIError where ring != nil && e.code == "invalid_call_state" {
            await staleRing(id)
        } catch {}
    }

    /// Link refused a Decline or a send to the assistant that named a ring
    /// (`409 invalid_call_state`): that ring is over there, and this phone may have missed the
    /// next one (the put-through's push lost, no stream). The call is read once and its view
    /// followed, so a put-through ringing for this phone rings here.
    private func staleRing(_ id: String) async {
        log("call=\(id) ring is over at Link; reading the call")
        await recheck(id)
    }

    /// The call this phone sent to the assistant has moved on since, as its newest view (on
    /// screen or seen lately, after the ended screen went away) shows: the assistant has it or
    /// put it through. A decline now would turn the put-through away. (A later ring of the call
    /// here, also one already gone from the screen, cancels the Decline itself: `declineOwed`.)
    private func movedOn(_ id: String) -> Bool {
        guard let v = latestView(id) else { return false }
        return v.stateValue == .assistant || v.stateValue == .screening || v.deviceValue == .assistant
    }

    /// The call of `turn` is still the one on screen, and live.
    private func still(_ turn: Int, _ id: String) -> Bool {
        turn == self.turn && current(id)?.isLive == true
    }

    /// A new call on this phone (`turn`). CallKit calls long over are forgotten now and then.
    private func nextTurn() {
        turn += 1
        if systemOver.count > 32 { systemOver.removeAll() }
    }

    /// A view a reply to a request of `turn` brought: kept and passed on whatever happened since,
    /// and handled like a stream view only while that turn is current. A reply never acts on a
    /// later ring, pick-up or call of this phone; `applyView` keeps views in version order.
    private func replied(_ v: CallView, turn: Int) {
        remember(v)
        listener?.callsSeen([v], all: false)
        if turn == self.turn { handleView(v) }
    }

    /// CallKit started a call (a pick-up, a placed call) this phone was done with meanwhile: an
    /// end told before CallKit knew the call got lost, so it is told again (CallKit ignores it
    /// for a call it ended itself).
    private func startedLate(_ uuid: UUID) {
        log("CallKit started a call that is over here; ending it")
        systemOver.insert(uuid)
        system.reportEnded(uuid, reason: .remoteEnded)
    }

    private func doPickup(_ id: String, uuid: UUID, turn: Int, backend b: CallBackend) async {
        sip.warmUp(b.sip)
        let shown = current(id)
        let started = await system.requestStart(uuid, caller: shown?.systemTitle ?? "Link", handle: shown?.number)
        // Ended here meanwhile, or the put-through's ring took its place (`pickupGivesWay`).
        guard still(turn, id), current(id)?.phase == .answering else {
            if started { startedLate(uuid) }
            return
        }
        guard started else {
            finish(CallEnd(ReceptionistRules.couldntPickUp, "iOS didn't start it"), report: nil)
            return
        }
        // CallKit's screen names the call by its handle until told otherwise.
        if let ui = current(id) { updateSystem(ui) }
        for round in 1...2 {
            do {
                let r = try await b.pickup(id)
                if still(turn, id) { reachable(true) }
                replied(r.call, turn: turn)
                // Hung up meanwhile: no join leg, so Link gives the call back to the assistant.
                guard still(turn, id), current(id)?.phase == .answering else { return }
                guard let join = r.join else {
                    finish(CallEnd(ReceptionistRules.couldntPickUp), report: .failed)
                    return
                }
                pickupAccepted = id
                log("picked up call=\(id); joining")
                joinLeg(b, extension: join.extension, callId: id, within: Self.joinInbound)
                return
            } catch let e as APIError {
                log("pickup call=\(id) refused status=\(e.httpStatus) code=\(e.code)")
                // The refusal is about this pick-up only, never the call on screen now.
                guard still(turn, id) else { return }
                if e.httpStatus == 401 {
                    unauthorized()
                    return
                }
                finish(ReceptionistRules.pickupRefusal(e.code, httpStatus: e.httpStatus), report: .failed)
                return
            } catch {
                guard still(turn, id), current(id)?.phase == .answering else { return }
                if error.isPinMismatch {
                    handlePinMismatch()
                    finish(CallEnd(ReceptionistRules.couldntPickUp, "The Link server's key changed"), report: .failed)
                    return
                }
                reachable(false)
                log("pickup call=\(id) attempt \(round) failed: network")
            }
        }
        finish(CallEnd(ReceptionistRules.couldntPickUp, "The Link server is out of reach"), report: .failed)
    }

    /// The assistant has the call again after a pick-up here (the join failed): it carries on.
    static let pickupBack = CallEnd(ReceptionistRules.couldntPickUp, ReceptionistRules.carriesOn)

    // MARK: - Joining

    /// Starts the join leg. A mute asked for before the leg existed (while Link answered, placed
    /// or handed the call over) goes to the leg at once, before its media starts.
    private func joinLeg(_ b: CallBackend, extension ext: String, callId: String, within seconds: TimeInterval) {
        let muted = current(callId)?.muted == true
        sip.join(b.sip, extension: ext, callId: callId, deadline: clock.now.addingTimeInterval(seconds))
        guard muted else { return }
        sip.setMuted(true)
        if current(callId)?.muted == false { update { $0.muted = true } }
    }

    // MARK: - Transcribe (contract 4.14)

    /// `PUT …/transcribe`. Whatever Link answers, the switch then shows what Link has: the highest
    /// version this phone accepted (another phone's newer change may have come first), or a later
    /// change of this phone still on its way. The answer acts only on the call of `turn` (the
    /// ring it was sent on): never on the put-through's ring or a pick-up of the same call.
    private func sendTranscribe(_ id: String, on: Bool, turn: Int, backend b: CallBackend) async {
        // Only this request's own wish goes when it is answered: a later tap stays on its way.
        func done() {
            if turn == self.turn, transcribeWanted?.callId == id, transcribeWanted?.on == on { transcribeWanted = nil }
        }
        do {
            let r = try await b.setTranscribe(id, enabled: on)
            done()
            log("transcribe call=\(id) \(on ? "on" : "off")")
            replied(r.call, turn: turn)
            if still(turn, id) { showTranscribe(id) }
        } catch let e as APIError {
            done()
            log("transcribe call=\(id) refused status=\(e.httpStatus) code=\(e.code)")
            guard still(turn, id) else { return }
            if e.httpStatus == 401 {
                unauthorized()
                return
            }
            if e.httpStatus == 404 {
                // An older server, or a call this phone may not change: no switch.
                transcribeHidden.insert(id)
                update {
                    $0.transcribe = nil
                    $0.transcribeError = nil
                }
                return
            }
            // Link records the call: on, and it stays on.
            if e.code == "transcribe_locked" { update { $0.transcribeLocked = true } }
            notMade(id, on: on)
        } catch {
            done()
            log("transcribe call=\(id) not reached")
            if still(turn, id) { notMade(id, on: on) }
        }
    }

    /// The dialer's Transcribe choice goes to Link before the call joins: the call can't connect
    /// meanwhile, so a quick answer never starts a recording the person turned off. Link not
    /// answering in `transcribeWait` lets the call go on, the switch showing what Link has.
    private func sendDialerChoice(_ id: String, on: Bool, backend b: CallBackend) async {
        transcribeWanted = (id, on)
        update {
            $0.transcribe = on
            $0.transcribeError = nil
        }
        let turn = self.turn
        let answered = await within(Self.transcribeWait) { await self.sendTranscribe(id, on: on, turn: turn, backend: b) }
        guard !answered, still(turn, id), transcribeWanted?.callId == id, transcribeWanted?.on == on else { return }
        log("transcribe call=\(id) no answer before the join")
        transcribeWanted = nil
        notMade(id, on: on)
    }

    /// The change to `on` didn't happen (yet): the switch shows what Link has, and says so unless
    /// another change is on its way or Link has it as asked anyway.
    private func notMade(_ id: String, on: Bool) {
        guard current(id)?.isLive == true, !transcribeHidden.contains(id) else { return }
        showTranscribe(id)
        guard transcribeWanted?.callId != id, let ui = current(id), ui.transcribe != on else { return }
        update { $0.transcribeError = TranscribeRules.couldntChange(to: on) }
    }

    /// The switch of the call `id` as Link has it now (`transcribed`).
    private func showTranscribe(_ id: String) {
        guard let ui = current(id), ui.isLive else { return }
        let next = transcribed(ui, view)
        if next != ui { call = next }
    }

    /// `ui`'s switch from Link's latest view `v` of it: the change this phone has on its way shows
    /// until Link answers it, except that once Link records the call (connected with Transcribe
    /// on) it shows on and locked at once. Unchanged without a `transcribe` from Link, or for a
    /// call whose switch is hidden.
    private func transcribed(_ ui: CallUi, _ v: CallView?) -> CallUi {
        guard !transcribeHidden.contains(ui.callId), let v, v.callId == ui.callId, let t = v.transcribe else { return ui }
        var next = ui
        if t && v.stateValue == .connected { next.transcribeLocked = true }
        if next.transcribeLocked {
            next.transcribe = true
        } else if let wanted = transcribeWanted, wanted.callId == ui.callId {
            next.transcribe = wanted.on
        } else {
            next.transcribe = t
        }
        // Changed since (Link made the change late, or another phone did): an old error no longer
        // says what is shown.
        if next.transcribe != ui.transcribe { next.transcribeError = nil }
        return next
    }

    /// Runs `work`, waiting at most `seconds` on the engine's clock: true when it finished in
    /// time. Past that the work carries on by itself.
    private func within(_ seconds: TimeInterval, _ work: @escaping @MainActor () async -> Void) async -> Bool {
        await withCheckedContinuation { (c: CheckedContinuation<Bool, Never>) in
            let once = Once(c)
            let timer = clock.schedule(after: seconds) { once.resume(false) }
            spawn {
                await work()
                timer.cancel()
                once.resume(true)
            }
        }
    }

    private func flushPendingEnded() {
        guard call?.phase == .ended else { return }
        endedBySystem.removeAll()
        sip.reset()
        listener?.callFinished()
    }

    // MARK: - Outgoing

    private func doPlace(raw: String, e164: String, localId: String, key: String, attempt: Int, transcribe: Bool?) async {
        guard let b = backend(), current(localId)?.phase == .calling else { return }
        let resp: PlaceCallResponse
        do {
            // Start POST /v1/calls concurrently while warming up Linphone on the main actor.
            async let placed = b.place(to: raw, idempotencyKey: key)
            if attempt == 1 { sip.warmUp(b.sip) }
            resp = try await placed
            reachable(true)
        } catch let e as APIError {
            if e.httpStatus == 401 {
                unauthorized()
            } else if current(localId)?.isLive == true {
                // Only this call: ended here meanwhile, the refusal never ends the next one.
                finish(placeError(e), report: nil)
            }
            return
        } catch {
            guard current(localId)?.phase == .calling else { return }
            if error.isPinMismatch {
                handlePinMismatch()
                finish(CallEnd("Couldn't place the call", "The Link server's key changed"), report: nil)
                return
            }
            if attempt >= Self.placeTries {
                reachable(false)
                finish(CallEnd("Couldn't place the call", "The Link server is out of reach"), report: nil)
                return
            }
            // A retry of the same tap reuses the idempotency key.
            retryTimer = clock.schedule(after: TimeInterval(attempt)) { [weak self] in
                self?.spawn { await self?.doPlace(raw: raw, e164: e164, localId: localId, key: key, attempt: attempt + 1, transcribe: transcribe) }
            }
            return
        }
        let callId = resp.call.callId
        guard current(localId)?.phase == .calling, let uuid = UUID(uuidString: callId) else {
            // Hung up while the request was in flight: the call exists now, so end it.
            spawn { _ = try? await b.hangup(callId) }
            return
        }
        update { $0.callId = callId }
        applyView(resp.call)
        pendingJoin = (callId, resp.join)
        log("placed call=\(callId)")
        ensureStream()
        startPolling(callId)
        // The dialer's Transcribe choice, when it isn't Link's default for this call: Link has it
        // before the call joins (and so before it can connect and be recorded).
        if let want = transcribe, let has = resp.call.transcribe, want != has {
            await sendDialerChoice(callId, on: want, backend: b)
            // Hung up meanwhile: `performEnd` hung it up on Link too.
            guard current(callId)?.phase == .calling else { return }
        }
        let caller = current(callId)?.callerTitle ?? PhoneFormat.display(e164)
        let started = await system.requestStart(uuid, caller: caller, handle: e164)
        if started, current(callId)?.isLive != true {
            startedLate(uuid)
            return
        }
        // CallKit's screen names the call by its handle until told otherwise.
        if started, !systemOver.contains(uuid) { system.update(uuid, caller: caller, handle: e164) }
        if !started, current(callId)?.phase == .calling {
            pendingJoin = nil
            serverHangup(callId)
            finish(CallEnd("Couldn't place the call", "iOS didn't start it"), report: nil)
        }
    }

    private func placeError(_ e: APIError) -> CallEnd {
        if let refusal = NumberRefusal(code: e.code) { return CallEnd(refusal.message) }
        if e.code == "line_busy" { return CallEnd("Another call is using the line.") }
        if e.httpStatus == 429 { return CallEnd("Too many calls in a short time. Try again in \(e.retryAfterS ?? 60) s.") }
        if e.httpStatus == 503 { return CallEnd("The line isn't available right now.") }
        if e.code == "device_disabled" { return CallEnd("This phone is paused on the server.") }
        return CallEnd("Couldn't place the call")
    }

    // MARK: - In call

    private func hangupLive(_ ui: CallUi) {
        if let leg = sip.leg, leg.callId == ui.callId, !leg.isOver {
            sip.hangup()
            guardTimer?.cancel()
            guardTimer = clock.schedule(after: Self.hangupGuard) { [weak self] in
                guard let self, let cur = self.current(ui.callId), cur.isLive else { return }
                if !Self.backToAssistant(cur) { self.serverHangup(ui.callId) }
                self.finish(self.ended(cur), report: nil)
            }
        } else {
            if !Self.backToAssistant(ui) { serverHangup(ui.callId) }
            finish(ended(ui), report: nil)
        }
    }

    /// A pick-up that hasn't connected: ending it here never hangs up on the caller; Link gives
    /// the call back to the assistant when the join leg doesn't come.
    static func backToAssistant(_ ui: CallUi) -> Bool { ui.pickup && ui.connectedAt == nil }

    private func serverHangup(_ callId: String) {
        guard !callId.hasPrefix("local-"), let b = backend() else { return }
        spawn { _ = try? await b.hangup(callId) }
    }

    private func onLeg(_ leg: SipLeg?) {
        guard let ui = call, let leg, leg.callId == ui.callId, ui.isLive else { return }
        var next = ui
        next.muted = leg.muted
        next.routes = leg.routes
        next.route = leg.route ?? ui.route
        next.codec = CallRules.codecLabel(leg.codec) ?? ui.codec
        switch leg.state {
        case .connected where ui.phase == .answering || ui.phase == .calling:
            next.phase = .connected
            next.connectedAt = clock.now
            call = next
            log("connected call=\(ui.callId) codec=\(leg.codec ?? "?")")
            if ui.direction == .outbound || ui.pickup, let uuid = systemUUID(ui.callId), !systemOver.contains(uuid) {
                system.reportOutgoingConnected(uuid)
            }
            listener?.callConnected()
            return
        case .failed, .ended:
            call = next
            legOver(next, failed: leg.state == .failed)
            return
        default:
            break
        }
        if next != ui { call = next }
    }

    /// The SIP leg is gone: learn why from the server (briefly), then end.
    private func legOver(_ ui: CallUi, failed: Bool) {
        let id = ui.callId
        let turn = self.turn
        spawn {
            var final: CallView?
            if let b = self.backend(), !id.hasPrefix("local-") {
                final = try? await self.withTimeout(Self.finalView) { try await b.call(id) }
            }
            if let final { self.remember(final) }
            guard self.still(turn, id), let cur = self.current(id) else { return }
            let report: SystemEndReason = failed ? .failed : .remoteEnded
            if let final, final.stateValue == .ended {
                if CallRules.newer(self.view, final) { self.view = final }
                self.finish(self.summary(final, cur), report: CallRules.systemReason(of: final))
            } else if Self.backToAssistant(cur) {
                // The join didn't come up (or this phone ended it): Link gives the call back to
                // the assistant.
                self.finish(self.endedBySystem.contains(id) ? self.ended(cur) : Self.pickupBack, report: .failed)
            } else {
                self.serverHangup(id)
                let end = failed && cur.connectedAt == nil ? CallEnd("Couldn't connect the call") : self.ended(cur)
                self.finish(end, report: report)
            }
        }
    }

    // MARK: - Quality

    /// A connected leg is over: its quality report goes to Link, once (the SIP engine makes one
    /// per leg), best effort: one try that nothing waits for and that is never retried. Whatever
    /// Link answers changes nothing here, and the next call never waits for it.
    private func legQuality(_ callId: String, _ report: CallQualityReport) {
        guard !callId.hasPrefix("local-"), let b = backend() else { return }
        // Hanging up while the Pixel is starting is not evidence of an audio fault.
        log("quality \(report.line)")
        spawn {
            do {
                try await b.reportQuality(callId, report)
            } catch let e as APIError {
                self.log("quality refused status=\(e.httpStatus)")
            } catch {
                self.log("quality not sent")
            }
        }
    }

    // MARK: - Server views

    private func ensureStream() {
        guard streamTask == nil, !isPinMismatch, wantStream, let b = backend() else { return }
        streamRetry?.cancel()
        streamGeneration += 1
        let gen = streamGeneration
        streamTask = Task { @MainActor [weak self] in
            var unauthorized = false
            var pinFailed = false
            do {
                for try await item in b.events() {
                    guard let self, self.streamGeneration == gen else { return }
                    switch item {
                    case .connected:
                        self.streamConnected = true
                        self.streamBackoff = 1
                        self.reachable(true)
                        self.listener?.streamConnected()
                    case .event(let e):
                        self.onEvent(e)
                    case .whatsapp(let e):
                        // Never a call's business: straight to the model.
                        self.listener?.whatsappChanged(e)
                    }
                }
            } catch let e as APIError where e.httpStatus == 401 {
                unauthorized = true
            } catch {
                if error.isPinMismatch {
                    pinFailed = true
                } else if let self, self.streamGeneration == gen, !self.streamConnected, self.clock.now.timeIntervalSince(self.lastOkAt) > Self.stale {
                    // Polling is the judge while the stream is down; a recent answer wins.
                    self.reachable(false)
                }
            }
            guard let self, self.streamGeneration == gen else { return }
            self.streamConnected = false
            self.streamTask = nil
            if unauthorized {
                self.unauthorized()
                return
            }
            if pinFailed {
                self.handlePinMismatch()
                return
            }
            if Task.isCancelled || !self.wantStream { return }
            let delay = self.streamBackoff
            self.streamBackoff = min(self.streamBackoff * 2, 8)
            self.streamRetry = self.clock.schedule(after: delay) { [weak self] in self?.ensureStream() }
        }
    }

    private var wantStream: Bool { foreground || call?.isLive == true }

    private func maybeStopStream() {
        guard !wantStream else { return }
        streamGeneration += 1
        streamTask?.cancel()
        streamTask = nil
        streamRetry?.cancel()
        streamConnected = false
    }

    private func startPolling(_ callId: String) {
        pollTimer?.cancel()
        pollTimer = clock.schedule(after: Self.firstPoll) { [weak self] in self?.pollTick(callId) }
    }

    private func pollTick(_ callId: String) {
        guard let ui = current(callId), ui.isLive else { return }
        if !streamConnected && !pollInFlight && !isPinMismatch { spawn { await self.poll(callId) } }
        pollTimer = clock.schedule(after: Self.pollEvery) { [weak self] in self?.pollTick(callId) }
    }

    /// Reads the call. `fresh`: the read a `hello` asks for, which a poll still on its way
    /// (sent before the hello) never stands in for. The answer of a read sent before the latest
    /// hello, or for an earlier ring, is passed on but never acts: the stream's list is newer.
    private func poll(_ callId: String, fresh: Bool = false) async {
        guard fresh || !pollInFlight, !isPinMismatch, let b = backend(), !callId.hasPrefix("local-") else { return }
        if !fresh { pollInFlight = true }
        defer { if !fresh { pollInFlight = false } }
        let turn = self.turn
        let hellos = self.hellos
        func upToDate() -> Bool { turn == self.turn && hellos == self.hellos }
        do {
            let v = try await b.call(callId)
            guard upToDate() else {
                remember(v)
                listener?.callsSeen([v], all: false)
                return
            }
            reachable(true)
            // As a stream event: a put-through of the call this phone is picking up rings too.
            replied(v, turn: turn)
        } catch let e as APIError {
            if upToDate(), e.httpStatus == 401 { unauthorized() }
        } catch {
            guard upToDate() else { return }
            if error.isPinMismatch {
                handlePinMismatch()
            } else {
                reachable(false)
            }
        }
    }

    /// Reads a call once to let its newest view decide, when no stream may tell: about a push held
    /// back for an older view, or after Link said a ring is over (`staleRing`). Ringing for this
    /// phone, it rings.
    private func recheck(_ callId: String) async {
        guard !isPinMismatch, let b = backend() else { return }
        let turn = self.turn
        guard let v = try? await withTimeout(Self.finalView, { try await b.call(callId) }) else { return }
        replied(v, turn: turn)
    }

    private func onEvent(_ e: LinkEvent) {
        switch e {
        case .hello(let hello):
            hellos += 1
            listener?.callsSeen(hello.activeCalls, all: true)
            hello.activeCalls.forEach(handleView)
            // The call on screen isn't in the list (it ended, or isn't this phone's now): read at
            // once, whatever poll is on its way.
            if let ui = call, ui.isLive, !ui.callId.hasPrefix("local-"), !hello.activeCalls.contains(where: { $0.callId == ui.callId }) {
                spawn { await self.poll(ui.callId, fresh: true) }
            }
        case .call(let v):
            listener?.callsSeen([v], all: false)
            handleView(v)
        case .device(let d):
            listener?.deviceChanged(d)
        case .sms(let m):
            listener?.smsChanged(m)
        case .favourites(let f):
            listener?.favouritesChanged(version: f.version)
        case .deleted(let d):
            listener?.deleted(d)
        case .settings(let s):
            listener?.settingsChanged(version: s.version)
        case .transcript(let t):
            listener?.transcriptChanged(t)
        case .liveTranscript(let t):
            listener?.liveTranscriptChanged(t)
        }
    }

    /// Keeps the newest view of a call, for the few calls seen lately. A view of an older ring
    /// than one seen (in a push) is never the newest.
    private func remember(_ v: CallView) {
        noteRing(v.callId, v.ring)
        if olderRing(v) { return }
        if let i = recentViews.firstIndex(where: { $0.callId == v.callId }) {
            guard CallRules.newer(recentViews[i], v) else { return }
            recentViews.remove(at: i)
        }
        recentViews.append(v)
        if recentViews.count > 8 { recentViews.removeFirst() }
    }

    /// The newest view this phone has of a call: the one on screen's, or one seen lately.
    private func latestView(_ callId: String) -> CallView? {
        let seen = recentViews.last { $0.callId == callId }
        guard let v = view, v.callId == callId else { return seen }
        guard let seen else { return v }
        return CallRules.newer(v, seen) ? seen : v
    }

    private func handleView(_ v: CallView) {
        // Older than the newest view this phone has of the call (a slow reply or poll): it never
        // ends, replaces or rings anything. Recents and the bar still hear of it (`callsSeen`).
        if let newest = latestView(v.callId), v.version < newest.version { return }
        // Nor does a view of an older ring than one this phone knows (only a push told of it),
        // unless the call ended.
        if olderRing(v) { return }
        remember(v)
        let screening = v.stateValue == .screening
        let putThrough = screening && v.deviceValue == .ringing
        // The put-through of a call this phone is picking up, or still shows as its first ring,
        // before its push: that gives way to the put-through's own ring (after the push, the push
        // did that).
        if putThrough, !dedupe.contains(PushDedupe.key(callId: v.callId, screened: true)) {
            pickupGivesWay(v.callId)
            firstRingGivesWay(v.callId)
        }
        // The ring the assistant took ended here a moment ago: its put-through rings anew.
        if let ui = call, ui.callId == v.callId, ui.isLive || !putThrough {
            applyView(v)
            return
        }
        // A call ringing for this phone that no push announced (the app is open): ring it too,
        // and the ring of a call the assistant put through.
        guard backend() != nil, call?.isLive != true, v.directionValue == .inbound, v.deviceValue == .ringing,
              v.stateValue == .ringing || screening, UUID(uuidString: v.callId) != nil else { return }
        let now = clock.now
        let received = ContinuousClock.now
        let key = PushDedupe.key(callId: v.callId, screened: screening)
        if dedupe.firstTime(key, now: now) {
            saveDedupe(dedupe.snapshot)
        } else {
            // Handled before: only a push held back for an older view rings now.
            guard let held = heldBack[key], v.version > held else { return }
            log("call=\(v.callId) rings after all: a newer view says so")
        }
        heldBack[key] = nil
        let expires = Timestamp.parse(v.ringExpiresAt) ?? now.addingTimeInterval(Self.defaultRing)
        // The caller from the view, as from a push: reported with its handle. The view is
        // applied after the report, so nothing reaches CallKit before it knows the call.
        startIncoming(v.callId, expiresAt: expires, caller: Self.caller(of: v), screened: screening, ring: v.ring)
        guard let uuid = systemUUID(v.callId) else { return }
        // A new CallKit call, also when a held-back push used its id.
        systemOver.remove(uuid)
        let observation = RingObservation(id: v.callId, ring: v.ring, source: "view", start: received, now: now)
        let shown = call
        let turn = self.turn
        system.reportIncoming(uuid, caller: shown?.systemTitle ?? "Link", handle: shown?.number) { [weak self] outcome in
            let elapsed = received.duration(to: .now)
            self?.reported(outcome, uuid: uuid, callId: v.callId, turn: turn)
            self?.logRing(elapsed, observation, outcome)
        }
        sendRing(observation, "received")
        applyView(v)
    }

    private func applyView(_ v: CallView) {
        guard let ui = call, ui.callId == v.callId, CallRules.newer(view, v) else { return }
        // A put-through rings as its own call: a view from before it (a late reply of the first
        // ring) never reaches it.
        if ui.screened, ui.isLive, CallRules.beforePutThrough(v) { return }
        view = v
        // A view of this same ring (the first ring's from before the put-through, the
        // put-through's from after it) gives it its number, if its push had none.
        if v.stateValue != .ended, ui.screened != CallRules.beforePutThrough(v) { takeRing(v.ring, for: ui) }
        var next = ui
        next.number = v.remote.shownNumber ?? ui.number
        // Only the view tells withheld from unavailable (a push's empty caller can't).
        next.withheld = v.remote.presentationValue == .restricted
        next.numberLoaded = true
        if next.number != ui.number { next.contact = next.number.flatMap { contact(for: $0, callId: v.callId) } }
        // A put-through: what the caller told the assistant, from the call view only.
        if next.screened, let screening = v.assistant?.screening {
            next.screenedName = screening.callerName.flatMap(ReceptionistRules.nonBlank)
            next.screenedReason = screening.reason.flatMap(ReceptionistRules.nonBlank)
        }
        // Suspected spam (contract 4.19): once labelled, labelled for the rest of the call.
        if v.suspectedSpam, !ui.suspectedSpam {
            next.suspectedSpam = true
            log("suspected spam call=\(v.callId)")
        }
        // Transcribe as Link has it, or the change on its way; none from an older server.
        next = transcribed(next, v)
        // Joining or connected while Link waits for the Pixel's audio: the screens keep saying "Connecting…".
        // Only a live call follows it; an ended view leaves what the call had at its end.
        if next.isLive, v.stateValue != .ended {
            next.audioPending = CallRules.audioPending(v)
            if next.audioPending != ui.audioPending {
                log("audio pending=\(next.audioPending)")
            }
        }
        // A view that stops this ring (Link sent the call to the assistant, another phone took
        // it): CallKit is told it ended, not a new caller line first.
        let stopsRing = next.phase == .ringing && CallRules.stopsRinging(v) && v.deviceValue != .answered
        if next != ui {
            call = next
            if ui.isLive, !stopsRing, next.number != ui.number || next.systemTitle != ui.systemTitle {
                updateSystem(next)
            }
        }
        switch next.phase {
        case .ringing:
            if stopsRing {
                finish(CallRules.end(of: v, screened: next.screened), report: CallRules.systemReason(of: v))
            }
        case .answering, .calling, .connected:
            if v.stateValue == .ended {
                finish(summary(v, next), report: CallRules.systemReason(of: v))
            } else if next.phase == .answering, !next.pickup, answerAccepted != v.callId,
                      v.deviceValue == .assistant || v.deviceValue == .answeredElsewhere {
                // Answered here, but before Link took the answer it sent the call to the assistant
                // (or another phone won): the ring is over quietly, as when this came first; the
                // answer's refusal then changes nothing.
                finish(CallRules.end(of: v, screened: next.screened), report: CallRules.systemReason(of: v))
            } else if next.pickup, next.phase == .answering, pickupAccepted == v.callId {
                // Picked up here, then the join failed: the assistant has the call again, or
                // another phone took it meanwhile.
                switch v.deviceValue {
                case .assistant: finish(Self.pickupBack, report: .failed)
                case .answeredElsewhere: finish(CallEnd(ReceptionistRules.couldntPickUp, ReceptionistRules.pickedUpElsewhere), report: .answeredElsewhere)
                default: break
                }
            }
        case .ended:
            break
        }
    }

    /// CallKit's caller line for the call on screen, unless that CallKit call is over (CallKit
    /// ended it: a late view while SIP shuts down).
    private func updateSystem(_ ui: CallUi) {
        guard !endedBySystem.contains(ui.callId), let uuid = systemUUID(ui.callId), !systemOver.contains(uuid) else { return }
        system.update(uuid, caller: ui.systemTitle, handle: ui.number)
    }

    /// Tells CallKit a call ended, once, unless CallKit ended it itself.
    private func endInCallKit(_ uuid: UUID, _ reason: SystemEndReason) {
        guard systemOver.insert(uuid).inserted else { return }
        system.reportEnded(uuid, reason: reason)
    }

    // MARK: - Ending

    private func finish(_ end: CallEnd, report: SystemEndReason?) {
        guard var ui = call, ui.isLive else { return }
        cancelTimers()
        pendingJoin = nil
        if let leg = sip.leg, leg.callId == ui.callId, !leg.isOver { sip.hangup() }
        ui.phase = .ended
        ui.end = end
        call = ui
        log("ended call=\(ui.callId): \(end.title)")
        if let report, !endedBySystem.contains(ui.callId), let uuid = systemUUID(ui.callId) {
            endInCallKit(uuid, report)
        }
        if end.missed, ui.isIncoming { notices.missed(ui) }
        maybeStopStream()
        let done = ui
        if pickupAccepted == ui.callId { pickupAccepted = nil }
        if answerAccepted == ui.callId { answerAccepted = nil }
        if transcribeWanted?.callId == ui.callId { transcribeWanted = nil }
        if transcribeSends?.callId == ui.callId { transcribeSends = nil }
        // The same call, still ended: its words may have changed since (Sent to the assistant
        // that had to decline, a contact renamed).
        endTimer = clock.schedule(after: Self.endShown) { [weak self] in
            guard let self, let shown = self.call, shown.callId == done.callId, shown.phase == .ended else { return }
            self.call = nil
            self.endedBySystem.removeAll()
            self.sip.reset()
            self.listener?.callFinished()
        }
    }

    private func cancelTimers() {
        ringTimer?.cancel()
        pollTimer?.cancel()
        guardTimer?.cancel()
        retryTimer?.cancel()
        endTimer?.cancel()
    }

    private func summary(_ v: CallView, _ ui: CallUi) -> CallEnd {
        ui.connectedAt != nil ? ended(ui) : CallRules.end(of: v)
    }

    private func ended(_ ui: CallUi) -> CallEnd {
        // A pick-up ended here before it connected: the caller stays with the assistant.
        if Self.backToAssistant(ui) { return CallEnd("Call ended", ReceptionistRules.carriesOn) }
        return CallEnd("Call ended", ui.connectedAt.map { CallRules.timer(clock.now.timeIntervalSince($0)) })
    }

    private func unauthorized() {
        finish(CallEnd("This phone was signed out"), report: .failed)
        listener?.unauthorized()
    }

    private func reachable(_ ok: Bool) {
        if ok {
            lastOkAt = clock.now
            isPinMismatch = false
        }
        listener?.reachabilityChanged(ok)
        if let ui = call, ui.isLive, ui.serverReachable != ok { update { $0.serverReachable = ok } }
    }

    private func handlePinMismatch() {
        isPinMismatch = true
        streamRetry?.cancel()
        listener?.pinMismatch()
        if let ui = call, ui.isLive, ui.serverReachable { update { $0.serverReachable = false } }
    }

    private func current(_ callId: String) -> CallUi? {
        guard let c = call, c.callId == callId else { return nil }
        return c
    }

    private func update(_ change: (inout CallUi) -> Void) {
        guard var c = call else { return }
        change(&c)
        call = c
    }

    // MARK: - Tasks

    /// Runs `work` on the main actor and keeps it until it ends, so `settle()` can wait for it.
    @discardableResult
    private func spawn(_ work: @escaping @MainActor () async -> Void) -> Task<Void, Never> {
        let id = UUID()
        let task = Task { @MainActor [weak self] in
            await work()
            self?.tasks[id] = nil
        }
        tasks[id] = task
        return task
    }

    private func withTimeout<T: Sendable>(_ seconds: TimeInterval, _ work: @escaping @Sendable () async throws -> T) async throws -> T {
        try await withThrowingTaskGroup(of: T.self) { group in
            group.addTask { try await work() }
            group.addTask {
                try await Task.sleep(nanoseconds: UInt64(seconds * 1_000_000_000))
                throw CancellationError()
            }
            let first = try await group.next()!
            group.cancelAll()
            return first
        }
    }

    /// Waits until every request the engine started has finished (tests).
    public func settle() async {
        for _ in 0..<200 {
            for _ in 0..<20 { await Task.yield() }
            let pending = Array(tasks.values)
            if pending.isEmpty { return }
            for t in pending { await t.value }
        }
    }
}

/// Resolves a CallKit action once, whichever comes first: the engine's result or the deadline.
@MainActor
private final class Resolved {
    private var action: (@MainActor (Bool) -> Void)?

    init(_ action: @escaping @MainActor (Bool) -> Void) { self.action = action }

    var done: Bool { action == nil }

    func resolve(_ value: Bool) {
        let a = action
        action = nil
        a?(value)
    }
}

/// Resumes a continuation once, whichever of its resumers comes first.
@MainActor
private final class Once {
    private var continuation: CheckedContinuation<Bool, Never>?

    init(_ continuation: CheckedContinuation<Bool, Never>) { self.continuation = continuation }

    func resume(_ value: Bool) {
        continuation?.resume(returning: value)
        continuation = nil
    }
}
