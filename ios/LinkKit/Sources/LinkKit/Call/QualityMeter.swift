import Foundation

/// The kind of network under a call: never which network (no name, address or identifier).
public enum NetworkKind: String, Sendable, Equatable, CaseIterable {
    case wifi, cellular, wired, other
    /// No usable network.
    case none
}

/// Follows one SIP leg for its quality report (`CallQualityReport`): once it connected, how
/// often its sound moved to another output and its network changed; at its end, the report,
/// once. The SIP engine keeps one per leg and tells it what happens; it never sends anything.
///
/// It keeps kinds only (earpiece, speaker, Bluetooth, wired; Wi-Fi, cellular, wired) and counts:
/// never a headset's or a network's name or identifier.
public struct CallQualityMeter: Sendable, Equatable {
    /// The leg connected (its report is owed).
    public private(set) var connected = false
    /// The report was made: nothing counts any more.
    public private(set) var over = false
    public private(set) var routeChanges = 0
    public private(set) var networkChanges = 0
    /// The network was lost (`.none`) and hasn't come back.
    public private(set) var networkLost = false
    /// The output the sound plays on; nil until one is known.
    private var route: RouteType?
    /// The last network the call had; nil until one is known.
    private var network: NetworkKind?

    public init() {}

    /// The leg connected: from now on changes count. `route` and `network`: what it starts on,
    /// nil while not known (the first one told then is the start). No network at that moment
    /// is taken as not known: the leg just connected over one.
    public mutating func connect(route: RouteType?, network: NetworkKind?) {
        guard !connected, !over else { return }
        connected = true
        self.route = route
        self.network = network == NetworkKind.none ? nil : network
        networkLost = false
    }

    /// The output the sound plays on now. Nil (no output for a moment while a headset comes or
    /// goes, or one Link has no kind for) changes nothing, so earpiece → nothing → Bluetooth is
    /// one change.
    public mutating func route(_ now: RouteType?) {
        guard counting, let now else { return }
        if let route, route != now { routeChanges += 1 }
        route = now
    }

    /// The phone's network now. A loss (`.none`) counts when a network comes back: of another
    /// kind, or the same kind after the loss. So Wi-Fi → cellular is one change, also when iOS
    /// reports no network between the two, and Wi-Fi → none → Wi-Fi is one too.
    public mutating func network(_ now: NetworkKind?) {
        guard counting, let now else { return }
        if now == NetworkKind.none {
            networkLost = true
            return
        }
        if networkLost || (network != nil && network != now) { networkChanges += 1 }
        networkLost = false
        network = now
    }

    private var counting: Bool { connected && !over }

    /// The leg is over: its report, once. Nil for a leg that never connected, and after the
    /// first time.
    public mutating func finish(_ end: QualityEnd, audio: LegAudio) -> CallQualityReport? {
        guard connected, !over else { return nil }
        over = true
        return CallQualityReport(audio: audio, end: end, routeChanges: routeChanges, networkChanges: networkChanges)
    }
}
