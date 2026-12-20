import LinkKit
import XCTest
@testable import Link

/// The call-quality line logged at the end of a call: the codec and numbers only.
final class CallQualityTests: XCTestCase {
    /// One of Linphone's samples, under Linphone's names.
    private struct Sample: LinphoneAudioStats {
        var localLossRate: Float = 0
        var localLateRate: Float = 0
        var latePacketsCumulativeNumber: UInt64 = 0
        var rtpCumPacketLoss: Int64 = 0
        var receiverLossRate: Float = 0
        var senderInterarrivalJitter: Float = 0
        var receiverInterarrivalJitter: Float = 0
        var jitterBufferSizeMs: Float = 0
        var roundTripDelay: Float = 0
        var fecRepairedPacketsNumber: UInt64 = 0
    }

    func testLine() {
        let q = CallQuality(
            codec: "opus", clockRate: 48000, rxLossRate: 1.24, rxLateRate: 0.5, latePackets: 12, lostPackets: 3,
            txLossRate: 0.3, rxJitter: 0.0031, txJitter: 0.024, jitterBufferMs: 100, roundTripDelay: 0.042,
            duration: 63, peakRxLossRate: 4, peakRxLateRate: 2.5, peakTxLossRate: 1, peakRxJitter: 0.12,
            peakTxJitter: 0.03)
        XCTAssertEqual(
            q.line,
            "codec=opus/48000 loss=1.2% late=0.5% late_packets=12 lost_packets=3 loss_tx=0.3% rtp_fec_repaired=0"
                + " jitter_rx=3ms jitter_tx=24ms jitter_buffer=100ms rtt=42ms duration=63s"
                + " peak_loss=4.0% peak_late=2.5% peak_loss_tx=1.0% peak_jitter_rx=120ms peak_jitter_tx=30ms")
        XCTAssertTrue(q.hasStats)
    }

    func testEmptyHasNoStats() {
        let q = CallQuality()
        XCTAssertFalse(q.hasStats)
        XCTAssertEqual(
            q.line,
            "codec=?/0 loss=0.0% late=0.0% late_packets=0 lost_packets=0 loss_tx=0.0% rtp_fec_repaired=0"
                + " jitter_rx=0ms jitter_tx=0ms jitter_buffer=0ms rtt=0ms duration=0s"
                + " peak_loss=0.0% peak_late=0.0% peak_loss_tx=0.0% peak_jitter_rx=0ms peak_jitter_tx=0ms")
    }

    /// Linphone names its RTCP numbers after the report they come from: the jitter in the
    /// reports this phone sends is what it measured on what it receives (jitter_rx, as on
    /// Android); the server's reports are about what this phone sends.
    func testLinphoneSamplesAreReadInThisPhonesDirections() {
        var q = CallQuality()
        q.record(Sample(
            localLossRate: 2.5, localLateRate: 1.5, latePacketsCumulativeNumber: 7, rtpCumPacketLoss: 11,
            receiverLossRate: 0.8, senderInterarrivalJitter: 0.031, receiverInterarrivalJitter: 0.004,
            jitterBufferSizeMs: 80, roundTripDelay: 0.021))
        XCTAssertEqual(q.rxJitter, 0.031)
        XCTAssertEqual(q.txJitter, 0.004)
        XCTAssertEqual(q.rxLossRate, 2.5)
        XCTAssertEqual(q.txLossRate, 0.8)
        XCTAssertEqual(q.lostPackets, 11)
        XCTAssertTrue(q.line.contains(" loss=2.5% late=1.5% late_packets=7 lost_packets=11 loss_tx=0.8% "), q.line)
        XCTAssertTrue(q.line.contains(" jitter_rx=31ms jitter_tx=4ms jitter_buffer=80ms rtt=21ms "), q.line)
        XCTAssertTrue(q.line.hasSuffix(" peak_jitter_rx=31ms peak_jitter_tx=4ms"), q.line)
    }

    /// A burst stays in the peaks when the last sample is clean or missing a number,
    /// and a burst in one direction never shows in the other.
    func testPeaksSurviveQuietAndMissingSamplesInEachDirection() {
        var q = CallQuality()
        q.record(Sample(localLossRate: 0.5, receiverLossRate: 0.2, senderInterarrivalJitter: 0.01, receiverInterarrivalJitter: 0.005))
        q.record(Sample(localLossRate: 4, localLateRate: 6, receiverLossRate: 0.2, senderInterarrivalJitter: 0.12, receiverInterarrivalJitter: 0.005))
        XCTAssertEqual(q.peakTxJitter, 0.005)
        XCTAssertEqual(q.peakTxLossRate, 0.2)
        q.record(Sample(localLossRate: 0.5, localLateRate: .nan, receiverLossRate: 3, senderInterarrivalJitter: 0.01, receiverInterarrivalJitter: 0.08))
        q.record(Sample(localLossRate: 0.5, receiverLossRate: 0.2, senderInterarrivalJitter: 0.01, receiverInterarrivalJitter: 0.005))
        XCTAssertEqual(q.rxLossRate, 0.5)
        XCTAssertEqual(q.rxJitter, 0.01)
        XCTAssertTrue(
            q.line.hasSuffix("peak_loss=4.0% peak_late=6.0% peak_loss_tx=3.0% peak_jitter_rx=120ms peak_jitter_tx=80ms"),
            q.line)
        // A clean, empty last sample (the stream already gone) has no stats of its own.
        var last = q
        last.record(Sample())
        XCTAssertFalse(last.hasStats)
        XCTAssertEqual(last.peakRxLossRate, 4)
    }

    /// Whatever arrives as the codec name, no address, number or token reaches the log.
    func testCodecNameCarriesNothingElse() {
        XCTAssertEqual(CallQuality.safeCodec("G722"), "G722")
        XCTAssertEqual(CallQuality.safeCodec("opus"), "opus")
        XCTAssertEqual(CallQuality.safeCodec("AMR-WB"), "AMR-WB")
        XCTAssertEqual(CallQuality.safeCodec("sip:attach0123456789abcdef@10.0.0.1"), "other")
        XCTAssertEqual(CallQuality.safeCodec("+31612345678"), "other")
        XCTAssertEqual(CallQuality.safeCodec("31612345678"), "other")
        XCTAssertEqual(CallQuality.safeCodec("attach0123456789abcdef"), "other")
        XCTAssertEqual(CallQuality.safeCodec("é"), "other")
        let line = CallQuality(codec: "sip:+31612345678@host;token=abcdef0123456789abcdef").line
        XCTAssertFalse(line.contains("@"), line)
        XCTAssertFalse(line.contains("31612345678"), line)
        XCTAssertFalse(line.contains("abcdef"), line)
        XCTAssertTrue(line.hasPrefix("codec=other/0 "), line)
    }

    /// The quality report's numbers: the peaks of loss and jitter (in ms), the last jitter buffer
    /// and round trip, the packet counts.
    func testTheReportsAudio() {
        var q = CallQuality(codec: "opus", clockRate: 48000)
        q.record(Sample(
            localLossRate: 2.6, latePacketsCumulativeNumber: 2, rtpCumPacketLoss: 5, receiverLossRate: 0.4,
            senderInterarrivalJitter: 0.0251, receiverInterarrivalJitter: 0.018, jitterBufferSizeMs: 120, roundTripDelay: 0.05))
        q.record(Sample(
            localLossRate: 0.5, latePacketsCumulativeNumber: 2, rtpCumPacketLoss: 5, receiverLossRate: 0.1,
            senderInterarrivalJitter: 0.004, receiverInterarrivalJitter: 0.003, jitterBufferSizeMs: 99.7, roundTripDelay: 0.0416))
        let report = CallQualityReport(audio: q.audio, end: .normal, routeChanges: 1, networkChanges: 1)
        XCTAssertEqual(report, CallQualityReport(
            codec: .opus, end: .normal, rxLossPct: 3, txLossPct: 0, rxJitterMs: 25, txJitterMs: 18, jitterBufferMs: 100, rttMs: 42,
            lostPackets: 5, latePackets: 2, routeChanges: 1, networkChanges: 1))
        XCTAssertEqual(CallQualityReport(audio: CallQuality().audio, end: .unknown, routeChanges: 0, networkChanges: 0).codec, .unknown)
        XCTAssertEqual(CallQualityReport(audio: CallQuality(codec: "G722").audio, end: .normal, routeChanges: 0, networkChanges: 0).codec, .g722)
    }

    func testNonFiniteNumbers() {
        let q = CallQuality(codec: "PCMA", clockRate: 8000, rxLossRate: .nan, roundTripDelay: .infinity)
        XCTAssertTrue(q.line.contains("loss=?%"), q.line)
        XCTAssertTrue(q.line.contains("rtt=?ms"), q.line)
    }
}
