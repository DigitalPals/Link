import Foundation
import Observation

/// The call the assistant has, while its view is open (contract 4.16): the call as this phone
/// sees it, and what is said, live. Read when the view opens, again after the event stream
/// (re)connects, when an event leaves a gap in the indexes, and when nothing was heard of the
/// call for a while (the stream may be down). `live_transcript` events put segments in place by
/// index. Held in memory only while the view is open, never written to disk, never logged: log
/// lines carry the call id, counts and error codes.
@MainActor
@Observable
public final class AssistantLiveModel {
    /// Nothing heard of the call for this long while the view is open: read it again.
    public static let quietRead: TimeInterval = 5

    /// The call whose view is open; nil while none is.
    public private(set) var callId: String?
    /// The call's latest view (versions only move forward).
    public private(set) var view: CallView?
    /// What is said so far, by index.
    public private(set) var segments: [LiveSegment] = []
    /// `404` on the live transcript while the call is live: an older server. No transcript.
    public private(set) var transcriptMissing = false
    /// `404` on the call itself: it is over (or no longer visible to this phone).
    public private(set) var gone = false
    /// The last read got no answer.
    public private(set) var unreachable = false
    /// Why Pick up didn't start (another call on the line); cleared by the next try.
    public var pickupError: String?

    @ObservationIgnored var api: @MainActor () -> LinkAPI? = { nil }
    @ObservationIgnored var onUnauthorized: @MainActor () -> Void = {}
    @ObservationIgnored private let clock: EngineClock
    @ObservationIgnored private let log: LinkLogger
    @ObservationIgnored private var task: Task<Void, Never>?
    @ObservationIgnored private var timer: EngineTimer?
    /// Bumped by every read and by closing: a late answer for an older one is dropped.
    @ObservationIgnored private var generation = 0
    @ObservationIgnored private var lastNews = Date.distantPast
    /// A read is on its way: another wish to read waits for it, then reads once more.
    @ObservationIgnored private var readAgain = false

    public init(clock: EngineClock, log: @escaping LinkLogger = { _ in }) {
        self.clock = clock
        self.log = log
    }

    /// Where the call is now.
    public var phase: LiveCallPhase {
        if gone { return .ended }
        if let view { return LiveTranscriptRules.phase(of: view) }
        return unreachable ? .unreachable : .loading
    }

    /// The view of `callId` opened (or shows again); `known`: its latest view on this phone.
    public func open(_ callId: String, known: CallView? = nil) {
        if self.callId != callId {
            stop()
            self.callId = callId
            view = nil
            segments = []
            transcriptMissing = false
            gone = false
            unreachable = false
            pickupError = nil
        }
        if let known { take(known) }
        read()
        scheduleQuietRead()
    }

    /// The view closed: what was said goes from memory.
    public func close(_ callId: String? = nil) {
        if let callId, callId != self.callId { return }
        stop()
        timer?.cancel()
        timer = nil
        self.callId = nil
        view = nil
        segments = []
        transcriptMissing = false
        gone = false
        unreachable = false
        pickupError = nil
    }

    /// Calls the stream or a poll showed; `all`: the `hello` list, every active call this phone
    /// may see, so a call missing from it is over.
    public func seen(_ views: [CallView], all: Bool) {
        guard let callId else { return }
        if let v = views.first(where: { $0.callId == callId }) {
            take(v)
        } else if all, view?.stateValue != .ended {
            gone = true
            lastNews = clock.now
        }
    }

    /// A `live_transcript` event: its segments go in place; a gap reads the whole again.
    public func changed(_ event: LiveTranscriptEvent) {
        guard let callId, event.callId == callId else { return }
        lastNews = clock.now
        let merged = LiveTranscriptRules.merge(segments, event.segments)
        if merged.segments != segments { segments = merged.segments }
        transcriptMissing = false
        if merged.gap {
            log("live transcript call=\(callId) gap at \(segments.count) segments; reading again")
            read()
        }
    }

    /// The event stream (re)connected: what it missed is read again.
    public func streamConnected() {
        guard callId != nil, phase != .ended else { return }
        read()
    }

    /// Sign-out: everything goes.
    func clear() {
        close()
    }

    private func take(_ v: CallView) {
        lastNews = clock.now
        guard CallRules.newer(view, v) else { return }
        view = v
        gone = false
        unreachable = false
        if v.stateValue == .ended { log("live call=\(callId ?? "") ended") }
    }

    private func stop() {
        generation += 1
        task?.cancel()
        task = nil
        readAgain = false
    }

    /// Reads the call and its live transcript together; one read at a time.
    private func read() {
        guard let callId, let api = api() else { return }
        if task != nil {
            readAgain = true
            return
        }
        let gen = generation
        task = Task { @MainActor [weak self] in
            async let call = Self.readCall(api, callId)
            async let live = Self.readLive(api, callId)
            let (c, l) = await (call, live)
            guard let self, gen == self.generation, self.callId == callId else { return }
            self.task = nil
            self.answered(callId, call: c, live: l)
            if self.readAgain {
                self.readAgain = false
                self.read()
            }
        }
    }

    private func answered(_ callId: String, call: Result<CallView, Error>, live: Result<LiveTranscript, Error>) {
        lastNews = clock.now
        switch call {
        case .success(let v):
            take(v)
        case .failure(let error):
            if let e = error as? APIError {
                if e.httpStatus == 401 {
                    onUnauthorized()
                    return
                }
                log("live call=\(callId) read failed status=\(e.httpStatus) code=\(e.code)")
                if e.httpStatus == 404 { gone = true }
            } else if !(error is CancellationError) {
                unreachable = true
            }
        }
        switch live {
        case .success(let t):
            let merged = LiveTranscriptRules.merge(segments, t.segments)
            if merged.segments != segments { segments = merged.segments }
            transcriptMissing = false
            log("live transcript call=\(callId) segments=\(t.segments.count)")
        case .failure(let error):
            // 404 while the call is live: an older server (once it ended, the call says so).
            if let e = error as? APIError, e.httpStatus == 404, phase != .ended, segments.isEmpty { transcriptMissing = true }
        }
    }

    /// While the view is open and the call isn't over: read again when nothing was heard of it
    /// for `quietRead`.
    private func scheduleQuietRead() {
        timer?.cancel()
        timer = clock.schedule(after: Self.quietRead) { [weak self] in
            guard let self, self.callId != nil else { return }
            if self.phase != .ended, self.clock.now.timeIntervalSince(self.lastNews) >= Self.quietRead { self.read() }
            if self.phase != .ended { self.scheduleQuietRead() }
        }
    }

    nonisolated private static func readCall(_ api: LinkAPI, _ callId: String) async -> Result<CallView, Error> {
        do { return .success(try await api.call(callId)) } catch { return .failure(error) }
    }

    nonisolated private static func readLive(_ api: LinkAPI, _ callId: String) async -> Result<LiveTranscript, Error> {
        do { return .success(try await api.liveTranscript(callId)) } catch { return .failure(error) }
    }

    /// Waits for the read on its way (tests).
    public func settle() async {
        for _ in 0..<20 {
            for _ in 0..<10 { await Task.yield() }
            guard let task else { return }
            await task.value
        }
    }
}
