import Foundation

// `POST /v1/calls/{call_id}/quality` (server/callsvc/contract/quality.go): the owning phone's
// media summary of one connected leg, sent once when the leg is over. Whole numbers and two
// fixed words only: never a number, an address, a device's name or an identifier (the call id
// is in the path).

/// The leg's codec, as Link names it.
public enum QualityCodec: String, Codable, Sendable, CaseIterable {
    case opus, g722, pcma, unknown

    /// The codec of a SIP stack's MIME type ("opus", "G722", "PCMA"); `unknown` for any other
    /// and before media ran.
    public init(mime: String?) {
        self = mime.flatMap { QualityCodec(rawValue: $0.lowercased()) } ?? .unknown
    }
}

/// How a connected leg ended: `normal` (hung up on either side), `network` (the connection
/// failed, or there was no network when it ended), `audio` (an audio interruption
/// on this phone or a timeout waiting for media), `unknown`.
public enum QualityEnd: String, Codable, Sendable, CaseIterable {
    case normal, network, audio, unknown
}

/// A leg's audio numbers as the SIP stack measured them: the largest loss and jitter of its
/// samples in each direction (rx: what this phone receives, tx: what it sends), the last
/// jitter buffer size and round trip, and the leg's packet counts.
public struct LegAudio: Sendable, Equatable {
    /// The codec's MIME type; nil or empty before media ran.
    public var codec: String?
    public var peakRxLossPct: Double
    public var peakTxLossPct: Double
    public var peakRxJitterMs: Double
    public var peakTxJitterMs: Double
    public var jitterBufferMs: Double
    public var rttMs: Double
    public var lostPackets: Int64
    public var latePackets: UInt64

    public init(
        codec: String? = nil, peakRxLossPct: Double = 0, peakTxLossPct: Double = 0, peakRxJitterMs: Double = 0,
        peakTxJitterMs: Double = 0, jitterBufferMs: Double = 0, rttMs: Double = 0, lostPackets: Int64 = 0, latePackets: UInt64 = 0
    ) {
        self.codec = codec
        self.peakRxLossPct = peakRxLossPct
        self.peakTxLossPct = peakTxLossPct
        self.peakRxJitterMs = peakRxJitterMs
        self.peakTxJitterMs = peakTxJitterMs
        self.jitterBufferMs = jitterBufferMs
        self.rttMs = rttMs
        self.lostPackets = lostPackets
        self.latePackets = latePackets
    }
}

/// The body of `POST /v1/calls/{call_id}/quality`. Every field is required, and each number is
/// kept to the range Link accepts (a value past it is sent as the limit, a negative one or one
/// that isn't a number as 0), so a report is never refused for one odd sample.
public struct CallQualityReport: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case codec, end
        case rxLossPct = "rx_loss_pct"
        case txLossPct = "tx_loss_pct"
        case rxJitterMs = "rx_jitter_ms"
        case txJitterMs = "tx_jitter_ms"
        case jitterBufferMs = "jitter_buffer_ms"
        case rttMs = "rtt_ms"
        case lostPackets = "lost_packets"
        case latePackets = "late_packets"
        case routeChanges = "route_changes"
        case networkChanges = "network_changes"
    }

    /// The largest value Link accepts for each kind of number.
    public static let maxPct = 100
    public static let maxMs = 60_000
    public static let maxPackets = 9_999_999
    public static let maxChanges = 9_999

    public var codec: QualityCodec
    public var end: QualityEnd
    /// Percent of packets lost, the largest of the leg's samples.
    public var rxLossPct: Int
    public var txLossPct: Int
    /// Interarrival jitter, the largest of the leg's samples.
    public var rxJitterMs: Int
    public var txJitterMs: Int
    public var jitterBufferMs: Int
    public var rttMs: Int
    /// Packets received lost, and received too late to play, over the whole leg.
    public var lostPackets: Int
    public var latePackets: Int
    /// The call's sound moved to another output (earpiece, speaker, Bluetooth, wired).
    public var routeChanges: Int
    /// The phone's network changed under the call (Wi-Fi, cellular, wired), or came back after it was lost.
    public var networkChanges: Int

    public init(
        codec: QualityCodec, end: QualityEnd, rxLossPct: Int = 0, txLossPct: Int = 0, rxJitterMs: Int = 0, txJitterMs: Int = 0,
        jitterBufferMs: Int = 0, rttMs: Int = 0, lostPackets: Int = 0, latePackets: Int = 0, routeChanges: Int = 0, networkChanges: Int = 0
    ) {
        self.codec = codec
        self.end = end
        self.rxLossPct = Self.clamp(rxLossPct, Self.maxPct)
        self.txLossPct = Self.clamp(txLossPct, Self.maxPct)
        self.rxJitterMs = Self.clamp(rxJitterMs, Self.maxMs)
        self.txJitterMs = Self.clamp(txJitterMs, Self.maxMs)
        self.jitterBufferMs = Self.clamp(jitterBufferMs, Self.maxMs)
        self.rttMs = Self.clamp(rttMs, Self.maxMs)
        self.lostPackets = Self.clamp(lostPackets, Self.maxPackets)
        self.latePackets = Self.clamp(latePackets, Self.maxPackets)
        self.routeChanges = Self.clamp(routeChanges, Self.maxChanges)
        self.networkChanges = Self.clamp(networkChanges, Self.maxChanges)
    }

    /// A leg's report from its audio numbers, rounded to whole numbers.
    public init(audio: LegAudio, end: QualityEnd, routeChanges: Int, networkChanges: Int) {
        self.init(
            codec: QualityCodec(mime: audio.codec), end: end,
            rxLossPct: Self.whole(audio.peakRxLossPct, Self.maxPct), txLossPct: Self.whole(audio.peakTxLossPct, Self.maxPct),
            rxJitterMs: Self.whole(audio.peakRxJitterMs, Self.maxMs), txJitterMs: Self.whole(audio.peakTxJitterMs, Self.maxMs),
            jitterBufferMs: Self.whole(audio.jitterBufferMs, Self.maxMs), rttMs: Self.whole(audio.rttMs, Self.maxMs),
            lostPackets: Int(clamping: max(0, min(audio.lostPackets, Int64(Self.maxPackets)))),
            latePackets: Int(clamping: min(audio.latePackets, UInt64(Self.maxPackets))),
            routeChanges: routeChanges, networkChanges: networkChanges
        )
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        self.init(
            codec: try c.decode(QualityCodec.self, forKey: .codec), end: try c.decode(QualityEnd.self, forKey: .end),
            rxLossPct: try c.decode(Int.self, forKey: .rxLossPct), txLossPct: try c.decode(Int.self, forKey: .txLossPct),
            rxJitterMs: try c.decode(Int.self, forKey: .rxJitterMs), txJitterMs: try c.decode(Int.self, forKey: .txJitterMs),
            jitterBufferMs: try c.decode(Int.self, forKey: .jitterBufferMs), rttMs: try c.decode(Int.self, forKey: .rttMs),
            lostPackets: try c.decode(Int.self, forKey: .lostPackets), latePackets: try c.decode(Int.self, forKey: .latePackets),
            routeChanges: try c.decode(Int.self, forKey: .routeChanges), networkChanges: try c.decode(Int.self, forKey: .networkChanges)
        )
    }

    /// One log line: the same words and numbers as the body, nothing else.
    public var line: String {
        "codec=\(codec.rawValue) end=\(end.rawValue) rx_loss=\(rxLossPct)% tx_loss=\(txLossPct)% rx_jitter=\(rxJitterMs)ms"
            + " tx_jitter=\(txJitterMs)ms jitter_buffer=\(jitterBufferMs)ms rtt=\(rttMs)ms lost_packets=\(lostPackets)"
            + " late_packets=\(latePackets) route_changes=\(routeChanges) network_changes=\(networkChanges)"
    }

    static func clamp(_ value: Int, _ limit: Int) -> Int { max(0, min(value, limit)) }

    /// `value` rounded, within 0...`limit`; 0 for a value that isn't a number.
    static func whole(_ value: Double, _ limit: Int) -> Int {
        guard value.isFinite else { return value == .infinity ? limit : 0 }
        return Int(max(0, min(value.rounded(), Double(limit))))
    }
}
