import Foundation
import XCTest
@testable import LinkKit

final class CallRulesTests: XCTestCase {
    func view(_ version: Int64, _ state: String, _ device: String, direction: String = "inbound", reason: String? = nil) -> CallView {
        CallView(callId: "c", version: version, direction: direction, state: state, endReason: reason, device: device, createdAt: "2026-12-10T21:04:05Z")
    }

    func testHighestVersionWins() {
        XCTAssertTrue(CallRules.newer(nil, view(1, "ringing", "ringing")))
        XCTAssertTrue(CallRules.newer(view(1, "ringing", "ringing"), view(2, "ended", "cleared")))
        XCTAssertFalse(CallRules.newer(view(2, "ended", "cleared"), view(1, "ringing", "ringing")))
        XCTAssertFalse(CallRules.newer(view(2, "ended", "cleared"), view(2, "ended", "cleared")))
        XCTAssertFalse(CallRules.newer(view(2, "ringing", "ringing"), view(2, "screening", "ringing")))
    }

    /// At the same version an end wins: after a restart Link ends a call at the version it had
    /// saved plus one, which this phone may have seen already.
    func testAnEndWinsATie() {
        XCTAssertTrue(CallRules.newer(view(2, "screening", "ringing"), view(2, "ended", "cleared", reason: "service_restart")))
        XCTAssertFalse(CallRules.newer(view(2, "ended", "cleared", reason: "service_restart"), view(2, "screening", "ringing")))
    }

    func testPhases() {
        XCTAssertEqual(CallRules.phase(of: view(1, "ringing", "ringing")), .ringing)
        XCTAssertEqual(CallRules.phase(of: view(2, "answering", "answered")), .answering)
        XCTAssertEqual(CallRules.phase(of: view(3, "connected", "answered")), .connected)
        XCTAssertEqual(CallRules.phase(of: view(3, "answering", "answered_elsewhere")), .ended)
        XCTAssertEqual(CallRules.phase(of: view(1, "dialing", "originator", direction: "outbound")), .calling)
        XCTAssertEqual(CallRules.phase(of: view(2, "connected", "originator", direction: "outbound")), .connected)
        XCTAssertEqual(CallRules.phase(of: view(3, "ended", "originator", direction: "outbound", reason: "remote_busy")), .ended)
    }

    func testStopsRingingAndSaysWhy() {
        XCTAssertFalse(CallRules.stopsRinging(view(1, "ringing", "ringing")))
        XCTAssertTrue(CallRules.stopsRinging(view(2, "answering", "answered_elsewhere")))
        XCTAssertEqual(CallRules.end(of: view(2, "answering", "answered_elsewhere")).title, "Answered on another phone")
        XCTAssertEqual(CallRules.end(of: view(3, "ended", "cleared", reason: "caller_cancelled")), CallEnd("Missed call", "the caller hung up", missed: true))
        XCTAssertEqual(CallRules.end(of: view(2, "ringing", "declined")).title, "Declined")
        XCTAssertEqual(CallRules.end(of: view(3, "ended", "originator", direction: "outbound", reason: "remote_busy")).title, "Busy")
        XCTAssertEqual(CallRules.endedCall(.outbound, .timeout).title, "No answer")
        XCTAssertTrue(CallRules.endedCall(.inbound, .timeout).missed)
        XCTAssertFalse(CallRules.answeredElsewhere.missed)
        XCTAssertTrue(CallRules.ringTimeout.missed)
    }

    /// Contract 5: how CallKit is told a call ended that wasn't ended on this phone.
    func testSystemEndReasons() {
        XCTAssertEqual(CallRules.systemReason(of: view(2, "answering", "answered_elsewhere")), .answeredElsewhere)
        XCTAssertEqual(CallRules.systemReason(of: view(2, "ringing", "declined")), .declinedElsewhere)
        XCTAssertEqual(CallRules.systemReason(of: view(3, "ended", "cleared", reason: "caller_cancelled")), .remoteEnded)
        XCTAssertEqual(CallRules.systemReason(of: view(3, "ended", "cleared", reason: "timeout")), .unanswered)
        XCTAssertEqual(CallRules.systemReason(of: view(4, "ended", "answered", reason: "completed")), .remoteEnded)
        XCTAssertEqual(CallRules.systemReason(of: view(4, "ended", "answered", reason: "answer_failed")), .failed)
        XCTAssertEqual(CallRules.systemReason(of: view(4, "ended", "originator", direction: "outbound", reason: "setup_failed")), .failed)
    }

    /// Design README 2.1: the contract carries no device names for live calls.
    func testLiveScreensNeverNameAnotherPhone() {
        for r in EndReason.allCases {
            for d in Direction.allCases {
                let end = CallRules.endedCall(d, r)
                for text in [end.title, end.detail, CallRules.reasonText(r)].compactMap({ $0 }) {
                    XCTAssertFalse(text.contains("iPhone") || text.contains("Galaxy"), text)
                }
            }
        }
    }

    func testCodecAndTimer() {
        XCTAssertEqual(CallRules.codecLabel("G722"), "HD voice · G.722")
        XCTAssertEqual(CallRules.codecLabel("opus"), "HD voice · Opus")
        XCTAssertEqual(CallRules.codecLabel("PCMA"), "G.711")
        XCTAssertNil(CallRules.codecLabel(nil))
        XCTAssertTrue(CallRules.isHd("g722"))
        XCTAssertFalse(CallRules.isHd("pcma"))
        XCTAssertEqual(CallRules.timer(0), "00:00")
        XCTAssertEqual(CallRules.timer(192), "03:12")
        XCTAssertEqual(CallRules.timer(3723), "1:02:03")
    }

    func testCallerTitle() {
        XCTAssertEqual(CallUi(callId: "c", direction: .inbound, phase: .ringing, number: "+31201234567").callerTitle, "020 123 4567")
        XCTAssertEqual(CallUi(callId: "c", direction: .inbound, phase: .ringing, withheld: true).callerTitle, "Withheld number")
        XCTAssertEqual(CallUi(callId: "c", direction: .inbound, phase: .ringing, numberLoaded: true).callerTitle, "Unknown number")
        XCTAssertEqual(CallUi(callId: "c", direction: .inbound, phase: .ringing).callerTitle, "Link")
    }

    /// The missed-call notice and the ended screen name the caller as the ringing call did,
    /// without the "Link" placeholder.
    func testKnownCaller() {
        var call = CallUi(callId: "c", direction: .inbound, phase: .ended)
        XCTAssertNil(call.knownCaller)
        call.numberLoaded = true
        XCTAssertEqual(call.knownCaller, "Unknown number")
        call.withheld = true
        XCTAssertEqual(call.knownCaller, "Withheld number")
        call.number = "+31612345678"
        XCTAssertEqual(call.knownCaller, "06 1234 5678")
        call.contact = ContactMatch(name: "Sanne Visser", label: "Mobile")
        XCTAssertEqual(call.knownCaller, "Sanne Visser")
        XCTAssertEqual(call.knownCaller, call.callerTitle)
    }

    func testLineStatus() {
        XCTAssertEqual(LineStatus.of(reachable: true, pushRegistered: true, disabled: false), .ready)
        XCTAssertEqual(LineStatus.of(reachable: false, pushRegistered: true, disabled: false), .offline)
        XCTAssertEqual(LineStatus.of(reachable: true, pushRegistered: false, disabled: false), .pushNotSetUp)
        XCTAssertEqual(LineStatus.of(reachable: true, pushRegistered: true, disabled: true), .paused)
        XCTAssertEqual(LineStatus.of(reachable: nil, pushRegistered: nil, disabled: false), .checking)
        XCTAssertEqual(LineStatus.ready.label, "Mobile · ready")
    }

    /// Earpiece and speaker only: one tap toggles the speaker; any headset: the menu.
    func testAudioButton() {
        let earpiece = AudioRoute(id: "e", type: .earpiece, name: "iPhone")
        let speaker = AudioRoute(id: "s", type: .speaker, name: "Speaker")
        let airpods = AudioRoute(id: "b", type: .bluetooth, name: "AirPods Pro")
        let wired = AudioRoute(id: "w", type: .wired, name: "Headphones")
        XCTAssertEqual(AudioButton.make(routes: [], current: nil), .none)
        XCTAssertEqual(AudioButton.make(routes: [earpiece, speaker], current: earpiece), .speaker(on: false, target: speaker))
        XCTAssertEqual(AudioButton.make(routes: [earpiece, speaker], current: nil), .speaker(on: false, target: speaker))
        XCTAssertEqual(AudioButton.make(routes: [earpiece, speaker], current: speaker), .speaker(on: true, target: earpiece))
        XCTAssertEqual(AudioButton.make(routes: [earpiece, speaker, airpods], current: airpods), .menu)
        XCTAssertEqual(AudioButton.make(routes: [earpiece, speaker, wired], current: speaker), .menu)
        XCTAssertEqual(AudioButton.make(routes: [speaker], current: speaker), .menu, "nothing to switch to: the menu shows what there is")
    }
}
