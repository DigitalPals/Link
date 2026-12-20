import Foundation
import Observation

/// Status and the Pixel's signal bars (contract 4.11). Reads `GET /v1/status` every 5 s
/// while the Status screen shows, every 30 s while a list with the bars shows, and never
/// otherwise; one read at a time, and an answer from before a sign-out is dropped.
@MainActor
@Observable
public final class StatusModel {
    /// Link's last answer; kept, faded, while Link can't be reached.
    public private(set) var status: StatusResponse?
    /// This phone's clock at that answer.
    public private(set) var answeredAt: Date?
    /// Link's clock minus this phone's, from the answer's `Date`.
    public private(set) var offset: TimeInterval = 0
    /// 404: an older Link without `GET /v1/status`. The bars and Settings' Status row hide.
    public private(set) var notFound = false
    /// The last read had no answer.
    public private(set) var unreachable = false
    /// 403 `device_disabled`.
    public private(set) var paused = false

    @ObservationIgnored var api: @MainActor () -> LinkAPI? = { nil }
    @ObservationIgnored var onUnauthorized: @MainActor () -> Void = {}
    @ObservationIgnored private let clock: EngineClock
    @ObservationIgnored private var screen = false
    @ObservationIgnored private var barsShown = false
    @ObservationIgnored private var reading = false
    @ObservationIgnored private var lastRead: Date?
    @ObservationIgnored private var timer: EngineTimer?
    @ObservationIgnored private var generation = 0
    /// Bumped by every reschedule: a timer from an older schedule doesn't start another.
    @ObservationIgnored private var loop = 0

    public init(clock: EngineClock) {
        self.clock = clock
    }

    /// Settings shows its Status row: Link has the endpoint, as far as this phone knows.
    public var available: Bool { !notFound }

    /// What's shown isn't Link's word now: no answer lately.
    public func stale(at now: Date) -> Bool {
        guard let answeredAt, !unreachable, !paused else { return true }
        return now.timeIntervalSince(answeredAt) > StatusRules.staleSeconds
    }

    /// The toolbar's signal; nil hides it (no Gateway paired, or an older Link).
    public func bars(at now: Date) -> StatusRules.Bars? {
        notFound ? nil : StatusRules.bars(status?.gateway, stale: stale(at: now))
    }

    /// Link's clock now.
    public func serverNow(_ now: Date) -> Date { now.addingTimeInterval(offset) }

    /// The Status screen shows (and the app is in front): read now and every 5 s.
    public func setScreenVisible(_ shown: Bool) {
        guard shown != screen else { return }
        screen = shown
        reschedule()
    }

    /// A list with the signal bars shows: every 30 s, and now if the last read is older.
    public func setBarsVisible(_ shown: Bool) {
        guard shown != barsShown else { return }
        barsShown = shown
        reschedule()
    }

    /// Read once now.
    public func refresh() {
        Task { await read() }
    }

    /// Sign-out: everything goes; a late answer is dropped.
    func clear() {
        generation += 1
        screen = false
        barsShown = false
        reading = false
        lastRead = nil
        timer?.cancel()
        timer = nil
        status = nil
        answeredAt = nil
        offset = 0
        notFound = false
        unreachable = false
        paused = false
    }

    /// The current interval, or nil when nothing shows.
    var interval: TimeInterval? {
        if screen { return StatusRules.pollSeconds }
        if barsShown { return StatusRules.barsPollSeconds }
        return nil
    }

    private func reschedule() {
        loop += 1
        timer?.cancel()
        timer = nil
        guard let interval else { return }
        // A read that ended just before (opening Status from the bars) counts.
        let since = lastRead.map { clock.now.timeIntervalSince($0) }
        let wait = since.map { $0 >= 0 && $0 < interval ? interval - $0 : 0 } ?? 0
        schedule(after: wait)
    }

    private func schedule(after seconds: TimeInterval) {
        let mine = (generation, loop)
        timer = clock.schedule(after: seconds) { [weak self] in
            guard let self, mine == (self.generation, self.loop) else { return }
            Task {
                await self.read()
                guard mine == (self.generation, self.loop), let interval = self.interval else { return }
                self.schedule(after: interval)
            }
        }
    }

    /// One read of `GET /v1/status`.
    func read() async {
        guard !reading, let api = api() else { return }
        let mine = generation
        reading = true
        defer { if mine == generation { reading = false } }
        do {
            let (answer, date) = try await api.status()
            guard mine == generation else { return }
            let now = clock.now
            lastRead = now
            status = answer
            answeredAt = now
            if let date { offset = date.timeIntervalSince(now) }
            notFound = false
            unreachable = false
            paused = false
        } catch {
            guard mine == generation, !(error is CancellationError) else { return }
            lastRead = clock.now
            if let api = error as? APIError {
                if api.httpStatus == 401 {
                    onUnauthorized()
                } else if api.code == "device_disabled" {
                    paused = true
                } else if api.httpStatus == 404 {
                    status = nil
                    answeredAt = nil
                    notFound = true
                } else {
                    unreachable = true
                }
            } else {
                unreachable = true
            }
        }
    }
}
