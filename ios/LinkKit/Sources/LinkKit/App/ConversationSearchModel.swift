import Foundation
import Observation

/// Recents' conversation search (`POST /v1/history/search`): what was said in calls, searched
/// on Link while Recents' own filter works on names and numbers. In memory only; neither the
/// query nor the calls found go to a log or to disk.
///
/// Typing sets the query at every key; a search goes out once typing pauses for
/// `ConversationSearchRules.debounce`. Each new query cancels the search on its way and bumps
/// a counter, so an answer to an older query (a slow one, or one that ignored the cancel) is
/// dropped rather than shown under the newer query. Show more pages with the answer's
/// `next_before`, for the same query only. An older Link (`404`) hides the section for good
/// until sign-out.
@MainActor
@Observable
public final class ConversationSearchModel {
    /// The query the results are for (trimmed); empty while nothing is searched.
    public private(set) var query = ""
    /// The calls found, newest first, each once.
    public private(set) var results: [HistoryEntry] = []
    /// A first page is on its way (typing paused, or waiting for the pause).
    public private(set) var searching = false
    /// Show more is on its way.
    public private(set) var loadingMore = false
    /// The next page's cursor; nil at the end.
    public private(set) var nextBefore: String?
    /// Why the last search failed, in plain words; nil after one that worked.
    public private(set) var error: String?
    /// The query is longer than Link takes.
    public private(set) var tooLong = false
    /// `404`: a Link from before conversation search. Recents' own filter stays.
    public private(set) var notFound = false
    /// The query has an answer (even an empty one).
    public private(set) var answered = false

    @ObservationIgnored var api: @MainActor () -> LinkAPI? = { nil }
    @ObservationIgnored var onUnauthorized: @MainActor () -> Void = {}
    @ObservationIgnored private let clock: EngineClock
    @ObservationIgnored private let log: LinkLogger
    @ObservationIgnored private var timer: EngineTimer?
    @ObservationIgnored private var task: Task<Void, Never>?
    /// Bumped by every new query and by sign-out: an answer for an older one is dropped.
    @ObservationIgnored private var token = 0

    public init(clock: EngineClock, log: @escaping LinkLogger = { _ in }) {
        self.clock = clock
        self.log = log
    }

    /// The section shows: something is typed, and Link has the search.
    public var active: Bool { !notFound && (!query.isEmpty || tooLong) }

    /// What Recents' search field holds now.
    public func setQuery(_ raw: String) {
        guard !notFound else { return }
        switch ConversationSearchRules.query(raw) {
        case .empty:
            reset()
        case .tooLong:
            reset()
            tooLong = true
        case .ok(let q):
            // The same query (a space added at the end): what shows, or is on its way, stands.
            if q == query && error == nil && (searching || answered) { return }
            stop()
            token += 1
            query = q
            loadingMore = false
            tooLong = false
            results = []
            nextBefore = nil
            error = nil
            answered = false
            searching = true
            let t = token
            timer = clock.schedule(after: ConversationSearchRules.debounce) { [weak self] in
                guard let self, t == self.token else { return }
                self.timer = nil
                self.start(t, before: nil)
            }
        }
    }

    /// Show more: the next page of the same query.
    public func loadMore() {
        guard !query.isEmpty, let next = nextBefore, !loadingMore, !searching else { return }
        loadingMore = true
        error = nil
        start(token, before: next)
    }

    /// Try again after a failure: the first page again, or the page that failed.
    public func retry() {
        guard !query.isEmpty, error != nil else { return }
        error = nil
        if answered, nextBefore != nil {
            loadingMore = true
            start(token, before: nextBefore)
        } else {
            searching = true
            start(token, before: nil)
        }
    }

    /// The call `callId` among the results (a call's detail opened from them).
    public func entry(_ callId: String) -> HistoryEntry? { results.first { $0.callId == callId } }

    /// Drops calls deleted meanwhile (on any phone).
    public func remove(_ callIds: Set<String>) {
        guard !callIds.isEmpty else { return }
        results.removeAll { callIds.contains($0.callId) }
    }

    private func start(_ t: Int, before: String?) {
        guard let api = api() else {
            searching = false
            loadingMore = false
            return
        }
        let request = HistorySearchRequest(query: query, before: before)
        task?.cancel()
        task = Task { @MainActor [weak self] in
            do {
                let page = try await api.searchHistory(request)
                guard let self, t == self.token, !Task.isCancelled else { return }
                self.take(page, paged: before != nil)
            } catch {
                guard let self, t == self.token, !(error is CancellationError) else { return }
                if Task.isCancelled { return }
                self.failed(error)
            }
        }
    }

    private func take(_ page: HistoryResponse, paged: Bool) {
        var seen = Set(results.map(\.callId))
        let fresh = page.entries.filter { seen.insert($0.callId).inserted }
        results = paged ? results + fresh : fresh
        // A time-limited scan can return no rows and still advance the cursor.
        nextBefore = page.nextBefore == nextBefore ? nil : page.nextBefore
        answered = true
        searching = false
        loadingMore = false
        error = nil
        log("conversation search answered results=\(results.count) more=\(nextBefore != nil)")
    }

    private func failed(_ failure: Error) {
        searching = false
        loadingMore = false
        guard let e = failure as? APIError else {
            error = ConversationSearchRules.unreachable
            return
        }
        log("conversation search failed status=\(e.httpStatus) code=\(e.code)")
        switch e.httpStatus {
        case 401:
            onUnauthorized()
        case 404, 405:
            notFound = true
            reset()
        default:
            error = e.httpStatus >= 500 ? ConversationSearchRules.serverProblem : ConversationSearchRules.refused
        }
    }

    private func stop() {
        timer?.cancel()
        timer = nil
        task?.cancel()
        task = nil
    }

    private func reset() {
        stop()
        token += 1
        query = ""
        results = []
        nextBefore = nil
        error = nil
        tooLong = false
        searching = false
        loadingMore = false
        answered = false
    }

    /// Sign-out: everything goes, and a newer Link may have the search.
    func clear() {
        reset()
        notFound = false
    }

    /// Waits for the search on its way (tests).
    public func settle() async {
        for _ in 0..<20 { await Task.yield() }
        await task?.value
    }
}
