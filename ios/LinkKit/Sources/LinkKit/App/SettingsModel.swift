import Foundation
import Observation

/// The shared settings on this phone (docs/server-settings.md A and B): one document on the
/// Link server, the same on every phone; this app knows its quiet hours, the Pixel's battery
/// care, transcripts and the assistant (the receptionist).
///
/// Read on foreground, when the event stream (re)connects, on its `settings` event, on a
/// `server.changed` notice, when the Quiet hours screen opens, and once more at `changes_at`
/// (a timer while the app is in front, never in the background; after a failed read in front,
/// again a little later). An older server answers 404: everything about quiet hours hides. A
/// change sends only the field the person changed, with the version it was made from; when
/// another phone changed the document meanwhile (`409 settings_changed`), it is read again
/// and the same one change sent once more.
@MainActor
@Observable
public final class SettingsModel {
    public static let unreachable = "Can't reach the Link server."
    public static let changedElsewhere = "Changed on another phone. Try again."
    public static let paused = "This phone is paused on the server."
    public static let serverProblem = "The Link server had a problem. Try again."
    /// A read Link refused for another reason (the code goes to the log).
    public static let readRefused = "Can't read the quiet hours from Link."
    /// A change Link refused for another reason (the code and field go to the log).
    public static let changeRefused = "Link refused this change."
    /// Seconds after `changes_at` (on Link's clock) before the timer reads again.
    static let changeMargin: TimeInterval = 2
    /// The read at `changes_at` brought the same `changes_at` back (this phone's clock runs
    /// ahead of the answer's `Date`): the next one waits at least this long.
    static let sameChangeWait: TimeInterval = 30
    /// After a failed read in front: the first wait before reading again, doubled after each
    /// failure up to `retryMost`.
    static let retryFirst: TimeInterval = 30
    static let retryMost: TimeInterval = 300

    /// Link's last answer; kept while Link can't be reached.
    public private(set) var settings: SettingsResponse?
    /// 404: an older Link without `GET /v1/settings`. Quiet hours hide.
    public private(set) var notFound = false
    /// Why the last read failed (the last answer stays); nil after one that worked.
    public private(set) var loadError: String?
    /// A change is on its way: the screen's controls are off.
    public private(set) var saving = false
    /// The change on its way, shown at once (one at a time, in either group).
    public private(set) var pendingChange: SettingsChange?
    /// Why the last change didn't happen; cleared by the next one.
    public private(set) var error: String?
    /// The last change asked for: which group `error` is about.
    public private(set) var lastChange: SettingsChange?
    @ObservationIgnored var onRetentionShortened: @MainActor () -> Void = {}
    /// Link answered: its `receptionist` group, nil without one (an older Link, or `404`).
    @ObservationIgnored var onReceptionist: @MainActor (Receptionist?) -> Void = { _ in }

    /// `error`, when it is about quiet hours.
    public var quietHoursError: String? {
        switch lastChange {
        case .batteryCare?, .transcripts?, .receptionist?, .ai?: nil
        case .quietHours?, nil: error
        }
    }

    /// `error`, when it is about battery care.
    public var batteryCareError: String? {
        if case .batteryCare? = lastChange { return error }
        return nil
    }

    /// `error`, when it is about the Transcripts switch.
    public var transcriptsError: String? {
        if case .transcripts? = lastChange { return error }
        return nil
    }

    /// `error`, when it is about Settings › Link AI.
    public var aiError: String? {
        if case .ai? = lastChange { return error }
        return nil
    }

    /// `error`, when it is about the Assistant section.
    public var receptionistError: String? {
        if case .receptionist? = lastChange { return error }
        return nil
    }

    @ObservationIgnored var api: @MainActor () -> LinkAPI? = { nil }
    @ObservationIgnored var onUnauthorized: @MainActor () -> Void = {}
    @ObservationIgnored private let clock: EngineClock
    @ObservationIgnored private let log: LinkLogger
    /// Link's clock minus this phone's, from the last answer's `Date`.
    @ObservationIgnored private var offset: TimeInterval = 0
    @ObservationIgnored private var reloadTask: Task<Void, Never>?
    /// A read was asked for while one was on its way: one more follows it.
    @ObservationIgnored private var reloadAgain = false
    @ObservationIgnored private var worker: Task<Void, Never>?
    @ObservationIgnored private var tasks: [UUID: Task<Void, Never>] = [:]
    @ObservationIgnored private var timer: EngineTimer?
    /// The read again after a failed one (`retryLater`), and the wait before the next.
    @ObservationIgnored private var retry: EngineTimer?
    @ObservationIgnored private var retryWait = retryFirst
    /// The app is in front: only then do the timers run.
    @ObservationIgnored private(set) var foreground = false
    /// The `changes_at` the timer last read for.
    @ObservationIgnored private var firedFor: Date?
    /// Bumped at sign-out: an answer for the phone before is dropped.
    @ObservationIgnored private var generation = 0
    /// Bumped by every answer taken: a read that began before another answer was taken
    /// doesn't put an older document back.
    @ObservationIgnored private var accepted = 0
    /// The newest version a `settings` event announced that no read has caught up with yet.
    /// An answer to this phone's own change that is older than it reads again: the event's
    /// own read may have failed, and taking the change's answer stops the retry.
    @ObservationIgnored private var announced: Int64?

    public init(clock: EngineClock, log: @escaping LinkLogger = { _ in }) {
        self.clock = clock
        self.log = log
    }

    /// Quiet hours as Link last gave them; nil before the first answer and on an older Link.
    public var quietHours: QuietHours? { notFound ? nil : settings?.quietHours }

    /// Settings' Quiet hours row and the screen show: an answer came, from a Link that has them.
    public var available: Bool { quietHours != nil }

    /// Quiet hours apply now (the keypad's chip).
    public var quietHoursActive: Bool { quietHours?.active == true }

    /// The group as the screen shows it: Link's, with the change on its way made on it.
    public var shown: QuietHoursGroup? {
        guard let stored = quietHours?.group else { return nil }
        guard let pending, case .success(let next) = SettingsRules.merge(stored, pending.patch) else { return stored }
        return next
    }

    /// The quiet hours change on its way.
    public var pending: QuietHoursChange? {
        if case .quietHours(let c)? = pendingChange { return c }
        return nil
    }

    /// The Pixel's battery care as Link last gave it; nil before the first answer, on an older
    /// Link, and from one without the group (the Pixel battery row hides).
    public var batteryCare: BatteryCare? { notFound ? nil : settings?.batteryCare }

    /// The battery care change on its way.
    public var pendingBatteryCare: BatteryCareChange? {
        if case .batteryCare(let c)? = pendingChange { return c }
        return nil
    }

    /// Battery care as the row shows it: Link's, with the change on its way made on it.
    public var shownBatteryCare: BatteryCare? {
        guard let stored = batteryCare else { return nil }
        guard let pendingBatteryCare, case .success(let next) = BatteryCareRules.merge(stored, pendingBatteryCare.patch) else { return stored }
        return next
    }

    /// Transcripts as Link last gave them; nil before the first answer, on an older Link, and
    /// from one without the group (the Transcripts switch hides).
    public var transcripts: Transcripts? { notFound ? nil : settings?.transcripts }

    /// The Transcripts switch on its way: on or off.
    public var pendingTranscripts: Bool? {
        if case .transcripts(let on)? = pendingChange { return on }
        return nil
    }

    /// Transcripts as the switch shows them: Link's, with the change on its way made on it.
    public var shownTranscripts: Transcripts? {
        guard var stored = transcripts else { return nil }
        if let on = pendingTranscripts { stored.enabled = on }
        return stored
    }

    /// The assistant as Link last gave it; nil before the first answer, on an older Link, and
    /// from one without the group (the Assistant section hides).
    public var receptionist: Receptionist? { notFound ? nil : settings?.receptionist }

    /// The Assistant change on its way.
    public var pendingReceptionist: ReceptionistChange? {
        if case .receptionist(let c)? = pendingChange { return c }
        return nil
    }

    /// The assistant as the section shows it: Link's, with the change on its way made on it.
    public var shownReceptionist: Receptionist? {
        guard let stored = receptionist else { return nil }
        guard let pendingReceptionist, case .success(let next) = ReceptionistRules.merge(stored, pendingReceptionist.patch) else { return stored }
        // A spam change on its way, read again from a Link without the field: no switch.
        if stored.spamToAssistant == nil, case .spamToAssistant = pendingReceptionist { return stored }
        return next
    }

    /// Link AI's settings as Link last gave them; nil before the first answer, on an older
    /// Link, and from one without the group (Settings › Link AI shows only the status).
    public var ai: AISettings? { notFound ? nil : settings?.ai }

    /// The Link AI change on its way.
    public var pendingAI: AIChange? {
        if case .ai(let c)? = pendingChange { return c }
        return nil
    }

    /// Link AI's settings as the screen shows them: Link's, with the change on its way made on it.
    public var shownAI: AISettings? {
        guard let stored = ai else { return nil }
        guard let pendingAI, case .success(let next) = AIRules.merge(stored, pendingAI.patch(on: stored)) else { return stored }
        return next
    }

    // MARK: Loading

    /// Reads the settings. One read at a time: a caller while one is on its way waits for it
    /// and for one more read after it (it may have begun before what the caller knows of).
    public func reload() async {
        if let running = reloadTask {
            reloadAgain = true
            await running.value
            return
        }
        let gen = generation
        let task = Task { @MainActor [weak self] in
            guard let self else { return }
            repeat {
                self.reloadAgain = false
                await self.load()
            } while self.reloadAgain && !Task.isCancelled
            // In the same turn as the last look at reloadAgain, so a reload() from now on
            // starts a read of its own rather than waiting on this finished one. After a
            // sign-out, reloadTask is cleared already and may be a newer task.
            if gen == self.generation { self.reloadTask = nil }
        }
        reloadTask = task
        await task.value
    }

    public func reloadSoon() {
        spawn { await self.reload() }
    }

    /// The `settings` event: the document is at `version` on the server.
    public func changed(version: Int64) {
        guard version != settings?.version || notFound else { return }
        announced = max(announced ?? version, version)
        reloadSoon()
    }

    /// The Quiet hours screen opened: read again, and forget an old error.
    public func screenOpened() {
        error = nil
        reloadSoon()
    }

    private func load() async {
        guard let api = api() else { return }
        let gen = generation
        let seen = accepted
        let heard = announced
        do {
            let (answer, date) = try await api.settings()
            guard gen == generation, isCurrent(answer, seen: seen) else { return }
            accept(answer, date: date)
            // Sent after every announcement known when it went out: it has caught up (a
            // newer one that came meanwhile has a read of its own after this one).
            if announced == heard { announced = nil }
            log("settings loaded version=\(answer.version) quiet_hours=\(answer.quietHours.mode)")
        } catch is CancellationError {
            return
        } catch let e as APIError where e.httpStatus == 401 {
            guard gen == generation else { return }
            onUnauthorized()
        } catch {
            // Another answer was taken since this read went out (a change's): it stands.
            guard gen == generation, seen == accepted else { return }
            readFailed(error)
        }
    }

    private func readFailed(_ failure: Error) {
        guard let e = failure as? APIError else {
            loadError = Self.unreachable
            retryLater()
            return
        }
        if e.httpStatus == 404 {
            // An older Link: nothing to show, nothing to read at changes_at.
            settings = nil
            notFound = true
            onReceptionist(nil)
            loadError = nil
            stopTimer()
            stopRetry()
            return
        }
        log("settings read failed status=\(e.httpStatus) code=\(e.code)\(e.field.map { " field=\($0)" } ?? "")")
        loadError = Self.readMessage(e)
        // Paused: Link answered, and reading again won't change that.
        if e.code == "device_disabled" { stopRetry() } else { retryLater() }
    }

    /// An answer to a request that went out when `seen` answers had been taken: false when
    /// another was taken since and this one is older, so it would put an older document
    /// back. A lower version alone isn't refused: a restored server may go back.
    private func isCurrent(_ answer: SettingsResponse, seen: Int) -> Bool {
        guard seen != accepted, let current = settings else { return true }
        return answer.version >= current.version
    }

    // MARK: Changing

    /// Checks a change against the quiet hours as shown; nil when it can be sent.
    public func check(_ change: QuietHoursChange) -> SettingsRefusal? {
        guard let shown else { return nil }
        if case .failure(let refusal) = SettingsRules.merge(shown, change.patch) { return refusal }
        return nil
    }

    /// Checks one quiet hours change, shows it at once and sends it. Returns why it can't be
    /// made (and sets `error`), or nil; a refusal from the server comes later, in `error`, and
    /// the screen goes back to Link's settings. A change while one is on its way is ignored
    /// (the controls are off then); a change to what is already set sends nothing.
    @discardableResult
    public func change(_ change: QuietHoursChange) -> String? {
        apply(.quietHours(change))
    }

    /// The same for a battery care change (Settings › Pixel battery).
    @discardableResult
    public func change(_ change: BatteryCareChange) -> String? {
        apply(.batteryCare(change))
    }

    /// The same for the Transcripts switch.
    @discardableResult
    public func changeTranscripts(_ on: Bool) -> String? {
        apply(.transcripts(on))
    }

    /// The same for one field of the Assistant section.
    @discardableResult
    public func change(_ change: ReceptionistChange) -> String? {
        apply(.receptionist(change))
    }

    /// The same for one field of Settings › Link AI. Shortening the retention is asked about
    /// on the screen first.
    @discardableResult
    public func change(_ change: AIChange) -> String? {
        apply(.ai(change))
    }

    private func apply(_ change: SettingsChange) -> String? {
        guard !saving else { return nil }
        lastChange = change
        guard let current = settings, !notFound else {
            error = Self.unreachable
            return Self.unreachable
        }
        switch change.merged(into: current) {
        case .failure(let refusal):
            let message = refusal.reason == .nothingToChange ? Self.unreachable : refusal.message
            error = message
            return message
        case .success:
            if change.unchanged(on: current) { return nil }
        }
        error = nil
        pendingChange = change
        saving = true
        let gen = generation
        worker = Task { @MainActor [weak self] in
            await self?.send(change, originalRetention: current.ai?.retentionDays)
            guard let self, gen == self.generation else { return }
            self.pendingChange = nil
            self.saving = false
            self.worker = nil
        }
        return nil
    }

    /// One change: made on Link's document, checked, sent with its version; after a 409 the
    /// document is read again and the change made on it and sent once more.
    private func send(_ change: SettingsChange, originalRetention: Int?) async {
        let gen = generation
        tries: for attempt in 0..<2 {
            guard let api = api(), let current = settings, !notFound else {
                error = Self.unreachable
                return
            }
            if case .failure(let refusal) = change.merged(into: current) {
                error = refusal.reason == .nothingToChange ? Self.unreachable : refusal.message
                return
            }
            // The other phone made the same change meanwhile.
            if change.unchanged(on: current) { return }
            // An extension can become an unconfirmed deletion after another phone's edit.
            if case .ai(.retentionDays) = change, current.ai?.retentionDays != originalRetention {
                error = Self.changedElsewhere
                return
            }
            do {
                let seen = accepted
                let (answer, date) = try await api.patchSettings(change.request(on: current))
                guard gen == generation else { return }
                log("settings saved version=\(answer.version) quiet_hours=\(answer.quietHours.mode)")
                // Another phone's newer change was read meanwhile: it stays.
                if isCurrent(answer, seen: seen) { accept(answer, date: date) }
                // Another phone's newer change was announced but not read (its read failed,
                // or is still on its way): read again rather than keep this older answer.
                if let heard = announced, answer.version < heard { reloadSoon() }
                return
            } catch let e as APIError where e.httpStatus == 409 {
                guard gen == generation else { return }
                log("settings changed on the server (version \(current.version)); reading them again")
                guard attempt == 0 else { break tries }
                do {
                    let seen = accepted
                    let (answer, date) = try await api.settings()
                    guard gen == generation else { return }
                    if isCurrent(answer, seen: seen) { accept(answer, date: date) }
                } catch {
                    guard gen == generation else { return }
                    fail(error)
                    // The read failed too, so Link's newer settings aren't shown: read
                    // them again later, as after any failed read.
                    if Self.readAgainAfter(error) { retryLater() }
                    return
                }
            } catch {
                guard gen == generation else { return }
                fail(error)
                return
            }
        }
        // Changed on another phone twice: show what it has now, and let the person try again.
        error = Self.changedElsewhere
        reloadSoon()
    }

    private func fail(_ failure: Error) {
        switch failure {
        case let e as APIError:
            if e.httpStatus == 401 {
                onUnauthorized()
            } else if e.httpStatus == 404 {
                // An older Link, as for a read: nothing to show, nothing to read again.
                settings = nil
                notFound = true
                onReceptionist(nil)
                loadError = nil
                stopTimer()
                stopRetry()
            } else {
                log("settings change refused code=\(e.code)\(e.field.map { " field=\($0)" } ?? "")")
                error = Self.changeMessage(e)
                // Paused: Link answered, and reading again won't change that.
                if e.code == "device_disabled" { stopRetry() }
            }
        case is CancellationError:
            break
        default:
            error = Self.unreachable
        }
    }

    /// Why a read failed, in plain words (codes and fields go to the log, not the screen).
    static func readMessage(_ e: APIError) -> String {
        if e.code == "device_disabled" { return paused }
        return e.httpStatus >= 500 ? serverProblem : readRefused
    }

    /// Why a change failed, in plain words (codes and fields go to the log, not the screen).
    static func changeMessage(_ e: APIError) -> String {
        switch e.code {
        case "device_disabled": return paused
        case "rate_limited": return "Too many changes in a short time. Try again in \(e.retryAfterS ?? 60) s."
        default: return e.httpStatus >= 500 ? serverProblem : changeRefused
        }
    }

    /// Takes Link's document, and reads it again when quiet hours next turn on or off.
    private func accept(_ answer: SettingsResponse, date: Date?) {
        if let date { offset = date.timeIntervalSince(clock.now) }
        accepted += 1
        let previousDays = settings?.ai?.retentionDays
        if settings != answer { settings = answer }
        if let previousDays, let days = answer.ai?.retentionDays, days < previousDays {
            onRetentionShortened()
        }
        onReceptionist(answer.receptionist)
        notFound = false
        loadError = nil
        stopRetry()
        retryWait = Self.retryFirst
        scheduleChange()
    }

    // MARK: changes_at

    /// One timer, at `changes_at` on Link's clock (and a little after): `active` changes
    /// then, so the keypad's chip and the screen follow without a notice. Only while the app
    /// is in front. `due`: also when that time has passed (false on coming to the front,
    /// whose own read follows).
    private func scheduleChange(due: Bool = true) {
        stopTimer()
        guard foreground, let q = quietHours, q.modeValue == .scheduled, let at = Timestamp.parse(q.changesAt) else { return }
        var wait = at.timeIntervalSince(clock.now.addingTimeInterval(offset)) + Self.changeMargin
        if firedFor == at { wait = max(wait, Self.sameChangeWait) }
        guard due || wait > 0 else { return }
        let gen = generation
        timer = clock.schedule(after: max(0, wait)) { [weak self] in
            guard let self, gen == self.generation, self.foreground else { return }
            self.timer = nil
            self.firedFor = at
            self.reloadSoon()
        }
    }

    private func stopTimer() {
        timer?.cancel()
        timer = nil
    }

    /// A read failed (a `settings` event's, the one at `changes_at`, any other): read again a
    /// little later (30 s, doubling up to 5 min, from the first again after an answer), so
    /// the chip isn't left wrong until the next trigger, whatever the mode. Only while in front.
    private func retryLater() {
        stopRetry()
        guard foreground else { return }
        let wait = retryWait
        retryWait = min(retryWait * 2, Self.retryMost)
        let gen = generation
        retry = clock.schedule(after: wait) { [weak self] in
            guard let self, gen == self.generation, self.foreground else { return }
            self.retry = nil
            self.reloadSoon()
        }
    }

    /// Whether a failed read is worth trying again: not a sign-out, an older Link or a
    /// paused phone, which Link answered.
    static func readAgainAfter(_ failure: Error) -> Bool {
        if failure is CancellationError { return false }
        guard let e = failure as? APIError else { return true }
        return e.httpStatus != 401 && e.httpStatus != 404 && e.code != "device_disabled"
    }

    private func stopRetry() {
        retry?.cancel()
        retry = nil
    }

    // MARK: Foreground

    /// The app came to the front or went to the background. In the background no timer
    /// runs (no read at `changes_at`, none after a failure) and the wait after a failure
    /// starts over; in front the timer is set again from the last answer, and LinkModel's
    /// own foreground read sets it from the new one.
    func setForeground(_ front: Bool) {
        guard front != foreground else { return }
        foreground = front
        if front {
            scheduleChange(due: false)
        } else {
            stopTimer()
            stopRetry()
            retryWait = Self.retryFirst
        }
    }

    // MARK: Account

    /// Sign-out: everything goes; a late answer is dropped.
    func clear() {
        generation += 1
        for t in tasks.values { t.cancel() }
        tasks = [:]
        reloadTask?.cancel()
        reloadTask = nil
        reloadAgain = false
        worker?.cancel()
        worker = nil
        stopTimer()
        stopRetry()
        retryWait = Self.retryFirst
        firedFor = nil
        offset = 0
        announced = nil
        settings = nil
        notFound = false
        loadError = nil
        saving = false
        pendingChange = nil
        lastChange = nil
        error = nil
    }

    /// The person saw the error.
    public func dismissError() {
        error = nil
    }

    // MARK: Plumbing

    private func spawn(_ work: @escaping @MainActor () async -> Void) {
        let id = UUID()
        tasks[id] = Task { @MainActor [weak self] in
            await work()
            self?.tasks[id] = nil
        }
    }

    /// Waits for every request this model started (tests).
    public func settle() async {
        for _ in 0..<50 {
            for _ in 0..<10 { await Task.yield() }
            var pending = Array(tasks.values)
            if let reloadTask { pending.append(reloadTask) }
            if let worker { pending.append(worker) }
            if pending.isEmpty { return }
            for t in pending { await t.value }
        }
    }
}
