import Foundation
import Observation

/// Settings › Gateway › This Pixel (contract 4.10, docs/pixel-management.md): the owner's saved
/// choices for the paired Pixel, and what the Pixel reports back.
///
/// `GET /v1/gateway` once when Settings shows (its row hides without a paired Pixel, on a
/// Link without `management`, and on an older Link that answers 404), every 5 s while This
/// Pixel is in front, on a `gateway.changed` notice, and never in the background. A change
/// sends `PATCH /v1/gateway` with only `management`: the revision it was made from and the one
/// setting changed (all three off to restore, or `reapply`). When the choices changed meanwhile
/// (`409 settings_changed`), they are read again and nothing is sent again: the person sees
/// what is saved now and decides.
@MainActor
@Observable
public final class PixelModel {
    public static let unreachable = SettingsModel.unreachable
    public static let changedElsewhere = "Changed on another phone. Check, then try again."
    public static let notPaired = "The Pixel is no longer paired."
    public static let paused = SettingsModel.paused
    public static let serverProblem = "Link couldn't save this. Try again."
    public static let changeRefused = SettingsModel.changeRefused

    /// Link's last answer; kept, faded, while Link can't be reached.
    public private(set) var status: GatewayStatus?
    /// This phone's clock at that answer.
    public private(set) var answeredAt: Date?
    /// Link's clock minus this phone's, from the answer's `Date`.
    public private(set) var offset: TimeInterval = 0
    /// 404: an older Link without `GET /v1/gateway`. This Pixel hides.
    public private(set) var notFound = false
    /// The last read had no answer.
    public private(set) var unreachable = false
    /// 403 `device_disabled`.
    public private(set) var paused = false
    /// A change is on its way: the controls are off.
    public private(set) var saving = false
    /// The change on its way, shown at once.
    public private(set) var pendingChange: PixelChange?
    /// Why the last change didn't happen; cleared by the next one.
    public private(set) var error: String?

    @ObservationIgnored var api: @MainActor () -> LinkAPI? = { nil }
    @ObservationIgnored var onUnauthorized: @MainActor () -> Void = {}
    @ObservationIgnored private let clock: EngineClock
    @ObservationIgnored private let log: LinkLogger
    @ObservationIgnored private var screen = false
    @ObservationIgnored private var timer: EngineTimer?
    @ObservationIgnored private var readTask: Task<Void, Never>?
    /// A read was asked for while one was on its way: one more follows it.
    @ObservationIgnored private var readAgain = false
    @ObservationIgnored private var worker: Task<Void, Never>?
    @ObservationIgnored private var tasks: [UUID: Task<Void, Never>] = [:]
    /// Bumped at sign-out: an answer for the phone before is dropped.
    @ObservationIgnored private var generation = 0
    /// Bumped by every reschedule: a timer from an older schedule doesn't start another.
    @ObservationIgnored private var loop = 0
    /// Bumped by every answer taken: a read that went out before a change's answer was taken
    /// doesn't put the older choices back.
    @ObservationIgnored private var accepted = 0

    public init(clock: EngineClock, log: @escaping LinkLogger = { _ in }) {
        self.clock = clock
        self.log = log
    }

    /// This Pixel's choices as Link last gave them; nil before the first answer, without a
    /// paired Pixel, on a Link without them and on an older Link (the row hides).
    public var management: PixelManagement? { notFound ? nil : status?.managed }

    /// Settings shows the Gateway section with This Pixel.
    public var available: Bool { management != nil }

    /// The choices as the screen shows them: Link's, with the change on its way made on them.
    public var shown: PixelManagement? {
        guard let m = management else { return nil }
        return pendingChange?.applied(to: m) ?? m
    }

    public var pixelFresh: Bool {
        guard let answeredAt, !unreachable, !paused else { return false }
        return PixelRules.fresh(status, sinceAnswer: clock.now.timeIntervalSince(answeredAt))
    }

    /// What's shown isn't Link's word now: no answer lately.
    public func stale(at now: Date) -> Bool {
        guard let answeredAt, !unreachable, !paused else { return true }
        return now.timeIntervalSince(answeredAt) > PixelRules.staleSeconds
    }

    /// Link's clock now.
    public func serverNow(_ now: Date) -> Date { now.addingTimeInterval(offset) }

    // MARK: Reading

    /// Settings shows: read once, for its row.
    public func settingsShown() {
        spawn { await self.reload() }
    }

    /// This Pixel is in front (and the app too): read now and every 5 s.
    public func setScreenVisible(_ shown: Bool) {
        guard shown != screen else { return }
        screen = shown
        if shown { error = nil }
        reschedule()
    }

    /// A `gateway.changed` notice: read again when there is something on screen to update.
    public func changed() {
        guard status != nil || screen else { return }
        spawn { await self.reload() }
    }

    /// Reads `GET /v1/gateway`. One read at a time: a caller while one is on its way waits for
    /// it and for one more read after it.
    public func reload() async {
        if let running = readTask {
            readAgain = true
            await running.value
            return
        }
        let gen = generation
        let task = Task { @MainActor [weak self] in
            guard let self else { return }
            repeat {
                self.readAgain = false
                await self.read()
            } while self.readAgain && !Task.isCancelled
            if gen == self.generation { self.readTask = nil }
        }
        readTask = task
        await task.value
    }

    private func read() async {
        guard let api = api() else { return }
        let gen = generation
        let seen = accepted
        do {
            let (answer, date) = try await api.gateway()
            // A change's answer was taken while this read was on its way: it stands.
            guard gen == generation, seen == accepted else { return }
            accept(answer, date: date)
        } catch is CancellationError {
            return
        } catch {
            guard gen == generation, seen == accepted else { return }
            readFailed(error)
        }
    }

    private func readFailed(_ failure: Error) {
        guard let e = failure as? APIError else {
            unreachable = true
            return
        }
        if e.httpStatus == 401 {
            onUnauthorized()
        } else if e.code == "device_disabled" {
            paused = true
        } else if e.httpStatus == 404 {
            olderLink()
        } else {
            log("gateway read failed status=\(e.httpStatus) code=\(e.code)")
            unreachable = true
        }
    }

    /// An older Link without `GET /v1/gateway`: nothing to show, nothing to read every 5 s.
    private func olderLink() {
        status = nil
        answeredAt = nil
        notFound = true
        unreachable = false
        paused = false
    }

    private func accept(_ answer: GatewayStatus, date: Date?) {
        let now = clock.now
        accepted += 1
        if status != answer { status = answer }
        answeredAt = now
        if let date { offset = date.timeIntervalSince(now) }
        notFound = false
        unreachable = false
        paused = false
    }

    private func reschedule() {
        loop += 1
        timer?.cancel()
        timer = nil
        guard screen else { return }
        schedule(after: 0)
    }

    private func schedule(after seconds: TimeInterval) {
        let mine = (generation, loop)
        timer = clock.schedule(after: seconds) { [weak self] in
            guard let self, mine == (self.generation, self.loop) else { return }
            self.spawn {
                await self.reload()
                guard mine == (self.generation, self.loop), self.screen, !self.notFound else { return }
                self.schedule(after: PixelRules.pollSeconds)
            }
        }
    }

    // MARK: Changing

    /// Shows one change at once and sends it. Returns why it can't be made (and sets `error`),
    /// or nil; a refusal from the server comes later, in `error`, and the screen goes back to
    /// Link's choices. A change while one is on its way is ignored (the controls are off then);
    /// a change to what is already saved sends nothing.
    @discardableResult
    public func change(_ change: PixelChange) -> String? {
        guard !saving else { return nil }
        guard let current = management else {
            error = Self.unreachable
            return Self.unreachable
        }
        if change.unchanged(on: current) { return nil }
        error = nil
        pendingChange = change
        saving = true
        let gen = generation
        worker = Task { @MainActor [weak self] in
            await self?.send(change, from: current)
            guard let self, gen == self.generation else { return }
            self.pendingChange = nil
            self.saving = false
            self.worker = nil
        }
        return nil
    }

    /// One `PATCH`, made from the revision shown. A `409` reads again and sends nothing more.
    private func send(_ change: PixelChange, from current: PixelManagement) async {
        guard let api = api() else {
            error = Self.unreachable
            return
        }
        let gen = generation
        do {
            let (answer, date) = try await api.patchGatewayManagement(change.request(revision: current.revision))
            guard gen == generation else { return }
            accept(answer, date: date)
            log("pixel management saved \(Self.describe(change))")
        } catch let e as APIError where e.httpStatus == 409 {
            guard gen == generation else { return }
            log("pixel management change refused code=\(e.code); reading it again")
            error = e.code == "gateway_not_paired" ? Self.notPaired : Self.changedElsewhere
            await reload()
        } catch {
            guard gen == generation else { return }
            fail(error)
        }
    }

    private func fail(_ failure: Error) {
        switch failure {
        case let e as APIError:
            if e.httpStatus == 401 {
                onUnauthorized()
            } else if e.httpStatus == 404 {
                olderLink()
            } else {
                log("pixel management change refused status=\(e.httpStatus) code=\(e.code)\(e.field.map { " field=\($0)" } ?? "")")
                switch e.code {
                case "device_disabled":
                    paused = true
                    error = Self.paused
                case "rate_limited":
                    error = "Too many changes in a short time. Try again in \(e.retryAfterS ?? 60) s."
                default:
                    error = e.httpStatus >= 500 ? Self.serverProblem : Self.changeRefused
                }
            }
        case is CancellationError:
            break
        default:
            error = Self.unreachable
        }
    }

    /// The log's words for a change: which setting, never more.
    static func describe(_ change: PixelChange) -> String {
        switch change {
        case .set(let s, let on): "\(s.rawValue)=\(on)"
        case .reapply: "reapply"
        case .restore: "restore"
        }
    }

    /// The person saw the error.
    public func dismissError() {
        error = nil
    }

    // MARK: Account

    /// Sign-out: everything goes; a late answer is dropped.
    func clear() {
        generation += 1
        loop += 1
        for t in tasks.values { t.cancel() }
        tasks = [:]
        readTask?.cancel()
        readTask = nil
        readAgain = false
        worker?.cancel()
        worker = nil
        timer?.cancel()
        timer = nil
        screen = false
        status = nil
        answeredAt = nil
        offset = 0
        notFound = false
        unreachable = false
        paused = false
        saving = false
        pendingChange = nil
        error = nil
        accepted = 0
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
            if let readTask { pending.append(readTask) }
            if let worker { pending.append(worker) }
            if pending.isEmpty { return }
            for t in pending { await t.value }
        }
    }
}
