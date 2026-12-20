import Foundation
import Observation

/// The open call's transcript (docs/transcripts.md, "In the apps"; contract 4.14). Read when the
/// call's detail opens, again on the `transcript` event for that call and when the event stream
/// reconnects for an editable or unfinished call (an event may have been missed). Held in memory only
/// while the detail shows, never written to disk, and never logged: log lines carry the call id,
/// the state and error codes.
@MainActor
@Observable
public final class TranscriptModel {
    public enum Phase: Sendable, Equatable {
        case closed
        /// The first read is on its way.
        case loading
        case ready
        case pending
        case failed
        /// `404`: no transcript, a deleted call, or an older server.
        case notFound
        /// No answer, and nothing to show yet.
        case unreachable
        /// `403 device_disabled`.
        case paused
    }

    /// The call whose detail is open; nil while none is.
    public private(set) var callId: String?
    public private(set) var phase: Phase = .closed
    /// Link's last answer for `callId`; kept on a failed reload, dropped when the detail closes.
    public private(set) var transcript: TranscriptResponse?
    /// A read is on its way while something already shows.
    public private(set) var refreshing = false
    /// A correction or a regenerate is on its way.
    public private(set) var saving = false

    /// What came of a correction or a regenerate: saved, or why not, in the screen's words.
    public enum EditOutcome: Sendable, Equatable {
        case saved
        /// The transcript changed on another phone: it is read again, and the sheet closes.
        case changed(String)
        case failed(String)
    }

    @ObservationIgnored var api: @MainActor () -> LinkAPI? = { nil }
    @ObservationIgnored var onUnauthorized: @MainActor () -> Void = {}
    /// A correction remembered a spelling: the vocabulary changed on Link.
    @ObservationIgnored var onRemembered: @MainActor () -> Void = {}
    @ObservationIgnored private let log: LinkLogger
    @ObservationIgnored private var task: Task<Void, Never>?
    /// Bumped by every read and by closing: a late answer for an older one is dropped.
    @ObservationIgnored private var generation = 0
    @ObservationIgnored private var reloadAfterSave = false

    public init(log: @escaping LinkLogger = { _ in }) {
        self.log = log
    }

    /// The detail of `callId` opened (or shows again): read it.
    public func open(_ callId: String) {
        if self.callId != callId {
            stop()
            self.callId = callId
            phase = .loading
            transcript = nil
            refreshing = false
            saving = false
        }
        load(callId)
    }

    /// The detail closed: its text goes from memory.
    public func close(_ callId: String? = nil) {
        if let callId, callId != self.callId { return }
        stop()
        self.callId = nil
        phase = .closed
        transcript = nil
        refreshing = false
        saving = false
    }

    /// The detail's Try again.
    public func retry() {
        if let callId { load(callId) }
    }

    /// A `transcript` event: the open call's transcript changed state.
    public func changed(_ event: TranscriptEvent) {
        guard let callId, event.callId == callId else { return }
        load(callId)
    }

    /// The event stream (re)connected: an event may have been missed while it was down (also
    /// the one for a summary made again).
    public func streamConnected() {
        guard let callId, phase != .failed else { return }
        if phase == .ready && transcript?.canEdit != true && transcript?.summaryUpdating != true { return }
        load(callId)
    }

    // MARK: Corrections

    /// Sends a correction of one segment (checked by `TranscriptEditRules.edit`). Its answer
    /// shows at once; a summary made again follows with a `transcript` event.
    public func edit(_ edit: TranscriptEditRules.Edit) async -> EditOutcome {
        let outcome = await send(edit.request)
        if outcome == .saved, edit.remember != nil { onRemembered() }
        return outcome
    }

    /// Asks Link to make the summary again from the conversation as it is now.
    public func regenerate() async -> EditOutcome {
        await send(.regenerate)
    }

    private func send(_ request: TranscriptEditRequest) async -> EditOutcome {
        guard let callId, let api = api(), !saving else { return .failed(TranscriptEditRules.unreachable) }
        guard transcript?.canEdit == true else { return .failed(TranscriptEditRules.notEditable) }
        // A read on its way would show the transcript from before the change.
        stop()
        refreshing = false
        saving = true
        let gen = generation
        reloadAfterSave = false
        defer {
            if self.callId == callId && generation == gen {
                saving = false
                if reloadAfterSave { load(callId) }
            }
        }
        let kind = request == .regenerate ? "regenerate" : "edit"
        do {
            let t = try await api.editTranscript(callId, request)
            guard self.callId == callId, gen == generation else { return .changed(TranscriptEditRules.notEditable) }
            transcript = t
            phase = Self.phase(of: t.stateValue)
            log("transcript call=\(callId) \(kind) saved summary_pending=\(t.summaryPending == true)")
            return .saved
        } catch let e as APIError {
            log("transcript call=\(callId) \(kind) failed status=\(e.httpStatus) code=\(e.code)")
            guard self.callId == callId, gen == generation else { return .failed(TranscriptEditRules.unreachable) }
            if e.httpStatus == 401 {
                onUnauthorized()
                return .failed(TranscriptEditRules.unreachable)
            }
            if e.httpStatus == 409 || e.httpStatus == 404 {
                // Changed on another phone (or gone): show it as Link has it now.
                load(callId)
                return .changed(e.httpStatus == 404 ? TranscriptEditRules.notEditable : TranscriptEditRules.changedElsewhere)
            }
            if e.httpStatus == 422 || e.httpStatus == 400 { return .failed(TranscriptEditRules.refused) }
            return .failed(request == .regenerate ? TranscriptEditRules.regenerateFailed : TranscriptEditRules.unreachable)
        } catch {
            if error is CancellationError { return .failed(TranscriptEditRules.unreachable) }
            log("transcript call=\(callId) \(kind) failed: no answer")
            return .failed(request == .regenerate ? TranscriptEditRules.regenerateFailed : TranscriptEditRules.unreachable)
        }
    }

    /// Calls deleted (here or on another phone): an open one's transcript is gone with it.
    public func deleted(_ callIds: some Collection<String>) {
        guard let callId, callIds.contains(callId) else { return }
        stop()
        transcript = nil
        refreshing = false
        saving = false
        phase = .notFound
    }

    /// Sign-out: everything goes.
    func clear() {
        close()
    }

    private func stop() {
        generation += 1
        task?.cancel()
        task = nil
    }

    private func load(_ callId: String) {
        // An event may already describe a newer result than the PATCH response.
        if saving {
            reloadAfterSave = true
            return
        }
        guard let api = api() else { return }
        stop()
        let gen = generation
        if phase != .loading { refreshing = true }
        task = Task { @MainActor [weak self] in
            let result: Result<TranscriptResponse, Error>
            do {
                result = .success(try await api.transcript(callId))
            } catch {
                result = .failure(error)
            }
            guard let self, gen == self.generation, self.callId == callId else { return }
            self.task = nil
            self.refreshing = false
            switch result {
            case .success(let t):
                self.transcript = t
                self.phase = Self.phase(of: t.stateValue)
                self.log("transcript call=\(callId) state=\(t.state) segments=\(t.segments.count)")
            case .failure(let error):
                self.failed(callId, error)
            }
        }
    }

    private func failed(_ callId: String, _ error: Error) {
        if error is CancellationError { return }
        guard let e = error as? APIError else {
            unanswered(.unreachable)
            return
        }
        log("transcript call=\(callId) read failed status=\(e.httpStatus) code=\(e.code)")
        if e.httpStatus == 401 {
            onUnauthorized()
        } else if e.httpStatus == 404 {
            transcript = nil
            phase = .notFound
        } else if e.code == "device_disabled" {
            unanswered(.paused)
        } else {
            unanswered(.unreachable)
        }
    }

    /// No answer: what already shows stays; with nothing shown, `phase`.
    private func unanswered(_ next: Phase) {
        if transcript == nil { phase = next }
    }

    /// Failed, and a state a newer server adds: no transcript to show.
    nonisolated static func phase(of state: TranscriptState) -> Phase {
        switch state {
        case .ready: .ready
        case .pending: .pending
        case .failed, .unknown: .failed
        }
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
