import Foundation
import LinkKit

/// The audio numbers Link reads from one of Linphone's `CallStats` samples, under
/// Linphone's own names (`CallStats` conforms in the engine; tests use a fake).
///
/// The RTCP-based ones are named after the report they come from: the report this
/// phone sends carries its own measurement of what it receives
/// (`senderInterarrivalJitter`), the server's report what it measured on what this
/// phone sends (`receiverInterarrivalJitter`, `receiverLossRate`).
protocol LinphoneAudioStats {
    var localLossRate: Float { get }
    var localLateRate: Float { get }
    var latePacketsCumulativeNumber: UInt64 { get }
    var rtpCumPacketLoss: Int64 { get }
    var receiverLossRate: Float { get }
    var senderInterarrivalJitter: Float { get }
    var receiverInterarrivalJitter: Float { get }
    var jitterBufferSizeMs: Float { get }
    var roundTripDelay: Float { get }
    var fecRepairedPacketsNumber: UInt64 { get }
}

/// A call's audio quality as Linphone measured it, logged once when the call ends.
///
/// Every number has this phone's direction: rx is what it receives (the other person's
/// voice), tx what it sends. The peaks are the largest values of Linphone's samples in
/// the call, so a burst stays visible when the last sample is clean. The same keys as
/// the Android app's `quality` line.
///
/// Only the codec's name and plain numbers: never a phone number, a SIP URI or the
/// join's one-time token, so the whole line can be logged as public.
struct CallQuality: Equatable {
    /// The codec's MIME type ("opus", "G722", "PCMA"); empty before media ran.
    var codec: String = ""
    /// The codec's RTP clock rate in Hz.
    var clockRate: Int = 0
    /// Received packets lost, percent of Linphone's last interval (`localLossRate`).
    var rxLossRate: Float = 0
    /// Received packets that came too late to play, percent of the last interval (`localLateRate`).
    var rxLateRate: Float = 0
    /// Received packets that came too late to play, since the call started.
    var latePackets: UInt64 = 0
    /// Received packets lost since the call started (`rtpCumPacketLoss`).
    var lostPackets: Int64 = 0
    /// Sent packets the server reported lost, percent of its last report (`receiverLossRate`).
    var txLossRate: Float = 0
    /// Jitter the phone measured on what it receives, in seconds (`senderInterarrivalJitter`).
    var rxJitter: Float = 0
    /// Jitter the server reported for what the phone sends, in seconds (`receiverInterarrivalJitter`).
    var txJitter: Float = 0
    /// The jitter buffer's size, in milliseconds.
    var jitterBufferMs: Float = 0
    /// Round trip delay, in seconds.
    var roundTripDelay: Float = 0
    /// Packets a separate RTP FEC stream repaired (`fecRepairedPacketsNumber`). Opus's
    /// in-band FEC is not counted there, and Link negotiates no FEC stream: 0 on Link's calls.
    var rtpFecRepaired: UInt64 = 0
    /// The call's duration, in seconds.
    var duration: Int = 0
    /// The largest `rxLossRate`, `rxLateRate`, `txLossRate`, `rxJitter` and `txJitter` seen.
    var peakRxLossRate: Float = 0
    var peakRxLateRate: Float = 0
    var peakTxLossRate: Float = 0
    var peakRxJitter: Float = 0
    var peakTxJitter: Float = 0

    /// Whether any statistic was measured (a stream that never ran reports only zeros).
    var hasStats: Bool {
        rxLossRate != 0 || rxLateRate != 0 || latePackets != 0 || lostPackets != 0 || txLossRate != 0
            || rxJitter != 0 || txJitter != 0 || jitterBufferMs != 0 || roundTripDelay != 0
    }

    /// Takes a sample's numbers in this phone's directions, and keeps the peaks.
    mutating func record(_ stats: some LinphoneAudioStats) {
        rxLossRate = stats.localLossRate
        rxLateRate = stats.localLateRate
        latePackets = stats.latePacketsCumulativeNumber
        lostPackets = stats.rtpCumPacketLoss
        txLossRate = stats.receiverLossRate
        rxJitter = stats.senderInterarrivalJitter
        txJitter = stats.receiverInterarrivalJitter
        jitterBufferMs = stats.jitterBufferSizeMs
        roundTripDelay = stats.roundTripDelay
        rtpFecRepaired = stats.fecRepairedPacketsNumber
        peakRxLossRate = Self.peak(rxLossRate, peakRxLossRate)
        peakRxLateRate = Self.peak(rxLateRate, peakRxLateRate)
        peakTxLossRate = Self.peak(txLossRate, peakTxLossRate)
        peakRxJitter = Self.peak(rxJitter, peakRxJitter)
        peakTxJitter = Self.peak(txJitter, peakTxJitter)
    }

    /// The leg's numbers for its quality report (`CallQualityReport`): the peaks of loss and
    /// jitter in each direction, the last jitter buffer size and round trip, the packet counts.
    var audio: LegAudio {
        LegAudio(
            codec: codec, peakRxLossPct: Double(peakRxLossRate), peakTxLossPct: Double(peakTxLossRate),
            peakRxJitterMs: Double(peakRxJitter) * 1000, peakTxJitterMs: Double(peakTxJitter) * 1000,
            jitterBufferMs: Double(jitterBufferMs), rttMs: Double(roundTripDelay) * 1000,
            lostPackets: lostPackets, latePackets: latePackets
        )
    }

    /// One log line, `key=value` pairs, times in milliseconds.
    var line: String {
        let fields: [String] = [
            "codec=\(codec.isEmpty ? "?" : Self.safeCodec(codec))/\(clockRate)",
            "loss=\(Self.fixed(rxLossRate, 1))%",
            "late=\(Self.fixed(rxLateRate, 1))%",
            "late_packets=\(latePackets)",
            "lost_packets=\(lostPackets)",
            "loss_tx=\(Self.fixed(txLossRate, 1))%",
            "rtp_fec_repaired=\(rtpFecRepaired)",
            "jitter_rx=\(Self.ms(rxJitter))ms",
            "jitter_tx=\(Self.ms(txJitter))ms",
            "jitter_buffer=\(Self.fixed(jitterBufferMs, 0))ms",
            "rtt=\(Self.ms(roundTripDelay))ms",
            "duration=\(duration)s",
            "peak_loss=\(Self.fixed(peakRxLossRate, 1))%",
            "peak_late=\(Self.fixed(peakRxLateRate, 1))%",
            "peak_loss_tx=\(Self.fixed(peakTxLossRate, 1))%",
            "peak_jitter_rx=\(Self.ms(peakRxJitter))ms",
            "peak_jitter_tx=\(Self.ms(peakTxJitter))ms",
        ]
        return fields.joined(separator: " ")
    }

    /// The codec's name when it looks like one (a letter, then up to 15 ASCII letters,
    /// digits or dashes: "opus", "G722", "AMR-WB"), otherwise "other".
    static func safeCodec(_ name: String) -> String {
        let scalars = Array(name.unicodeScalars)
        guard (1...16).contains(scalars.count), let first = scalars.first,
              first.isASCII, CharacterSet.letters.contains(first),
              scalars.allSatisfy({ ($0.isASCII && CharacterSet.alphanumerics.contains($0)) || $0 == "-" })
        else { return "other" }
        return name
    }

    /// The larger of a sample and the peak so far; a sample that isn't a number keeps the peak.
    private static func peak(_ now: Float, _ prior: Float) -> Float {
        guard now.isFinite else { return prior }
        guard prior.isFinite else { return now }
        return max(now, prior)
    }

    private static func ms(_ seconds: Float) -> String { fixed(seconds * 1000, 0) }

    private static func fixed(_ value: Float, _ digits: Int) -> String {
        guard value.isFinite else { return "?" }
        return String(format: "%.\(digits)f", Double(value))
    }
}
