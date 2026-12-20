import Foundation
import XCTest
@testable import LinkKit

/// Suspected spam (contract 4.19): the label read from the fixtures, its words, the Settings
/// switch, Recents, and the call itself: CallKit's line while it rings, and the ring Link takes to
/// the assistant ending as when another phone sent it.
final class SpamRulesTests: XCTestCase {
    func testTheFixturesCarryTheLabel() throws {
        for name in ["call_inbound_spam_ringing.json", "call_inbound_spam_sent.json", "call_inbound_spam_assistant.json"] {
            XCTAssertTrue(try LinkJSON.decode(CallView.self, from: try Repo.fixture(name)).suspectedSpam, name)
        }
        for name in ["call_inbound_ringing.json", "call_inbound_assistant.json", "call_inbound_screening.json"] {
            XCTAssertFalse(try LinkJSON.decode(CallView.self, from: try Repo.fixture(name)).suspectedSpam, "\(name): no label")
        }
        let spam = try LinkJSON.decode(HistoryResponse.self, from: try Repo.fixture("history_response_spam.json")).entries
        XCTAssertEqual(spam.map(\.suspectedSpam), [true, true])
        let plain = try LinkJSON.decode(HistoryResponse.self, from: try Repo.fixture("history_response.json")).entries
        XCTAssertTrue(plain.allSatisfy { !$0.suspectedSpam })
        // The Recents cache keeps it (the history is saved as Link sent it).
        let again = try LinkJSON.decode(HistoryResponse.self, from: try LinkJSON.encode(HistoryResponse(entries: spam))).entries
        XCTAssertEqual(again, spam)
    }

    /// The setting: Link's own value, the default on, and nil from a Link without it.
    func testTheSettingFromLink() throws {
        let s = try LinkJSON.decode(SettingsResponse.self, from: try Repo.fixture("settings_response.json"))
        XCTAssertEqual(s.receptionist?.spamToAssistant, false)
        let fresh = try LinkJSON.decode(SettingsResponse.self, from: try Repo.fixture("settings_response_default.json"))
        XCTAssertEqual(fresh.receptionist?.spamToAssistant, true, "on by default")
        XCTAssertEqual(ReceptionistRules.defaultReceptionist.spamToAssistant, true)
        let older = try LinkJSON.decode(Receptionist.self, from: Data(#"{"enabled":true,"answer_after_s":12,"during_quiet_hours":false,"available":true}"#.utf8))
        XCTAssertNil(older.spamToAssistant, "an older Link: the switch hides")
        XCTAssertFalse(String(decoding: try LinkJSON.encode(older), as: UTF8.self).contains("spam"))
    }

    /// The `assistant.answered` push of a labelled call: iOS shows the server's labelled text
    /// itself (also as the banner while Link is open); the app reads only the call id from it.
    func testTheAnsweringPushOfALabelledCall() throws {
        let json = try Repo.fixture("push_apns_assistant_answered_spam.json")
        XCTAssertEqual(AlertPush.parse(json: json), .assistantAnswered(callId: "9e0f1a2b-3c4d-4e5f-8a6b-7c8d9e0f1a2b"))
        let payload = try XCTUnwrap(try JSONSerialization.jsonObject(with: json) as? [String: Any])
        let alert = try XCTUnwrap((payload["aps"] as? [String: Any])?["alert"] as? [String: Any])
        XCTAssertEqual(alert["title"] as? String, SpamRules.alertTitle)
        XCTAssertEqual(alert["body"] as? String, SpamRules.alertBody)
        XCTAssertEqual(SpamRules.alertTitle, "Suspected spam call")
        XCTAssertEqual(SpamRules.alertBody, "The assistant is answering it. Open Link to follow it or pick up.")
    }

    /// A change of the switch alone sends that field alone; it never sends a notice; a Link that
    /// doesn't send the field never gets it.
    func testTheSwitchSendsItsFieldOnlyToALinkThatHasIt() throws {
        XCTAssertEqual(
            String(decoding: try LinkJSON.encode(SettingsChange.receptionist(.spamToAssistant(false)).request(version: 4)), as: UTF8.self),
            #"{"receptionist":{"spam_to_assistant":false},"version":4}"#
        )
        let on = Receptionist(enabled: true, answerAfterS: 15, duringQuietHours: true, available: true, spamToAssistant: true)
        let doc = SettingsResponse(version: 3, quietHours: QuietHours(mode: "off"), receptionist: on)
        XCTAssertTrue(SettingsChange.receptionist(.spamToAssistant(true)).unchanged(on: doc))
        XCTAssertFalse(SettingsChange.receptionist(.spamToAssistant(false)).unchanged(on: doc))
        guard case .success(let off) = SettingsChange.receptionist(.spamToAssistant(false)).merged(into: doc) else { return XCTFail("refused") }
        XCTAssertEqual(off.receptionist?.spamToAssistant, false)
        XCTAssertEqual(off.receptionist?.enabled, true, "the rest kept")
        XCTAssertNil(ReceptionistRules.notice(on, off.receptionist!), "no notice, even while the assistant is on")

        var older = doc
        older.receptionist?.spamToAssistant = nil
        guard case .failure(let refusal) = SettingsChange.receptionist(.spamToAssistant(false)).merged(into: older) else {
            return XCTFail("sent to a Link that would refuse the field")
        }
        XCTAssertEqual(refusal.field, "receptionist.spam_to_assistant")
        // The other fields still go to that Link, and leave the setting absent.
        guard case .success(let merged) = SettingsChange.receptionist(.answerAfter(18)).merged(into: older) else { return XCTFail("refused") }
        XCTAssertNil(merged.receptionist?.spamToAssistant)
    }

    func testTheWords() {
        XCTAssertEqual(SpamRules.label, "Suspected spam")
        XCTAssertEqual(SpamRules.switchTitle, "Suspected spam goes to the assistant")
        // The label alone never sends a favourite's call or a Ring only call (contract 4.19).
        XCTAssertEqual(SpamRules.switchLine, "Google Phone on the Pixel flags the call. Favourites and Ring only calls still ring.")
        XCTAssertTrue(AIRules.rulesFooter.contains("never sends a favourite's call, or a call set to Ring only, to the assistant"))
    }

    /// CallKit's one line: the label first, then the caller, which is never left out. A long name
    /// is cut at a word to keep the line at 40 characters; a number is never cut.
    func testCallKitsLine() {
        var call = CallUi(callId: "c", direction: .inbound, phase: .ringing, number: "+31201234567", numberLoaded: true)
        XCTAssertEqual(call.systemTitle, "020 123 4567")
        call.suspectedSpam = true
        XCTAssertEqual(call.systemTitle, "Suspected spam · 020 123 4567")
        XCTAssertEqual(call.callerTitle, "020 123 4567", "Link's own screens keep the caller as it is")

        call.contact = ContactMatch(name: "Anna de Vries", label: "Mobile")
        XCTAssertEqual(call.systemTitle, "Suspected spam · Anna de Vries")
        call.contact = ContactMatch(name: "Maximiliaan van Oldenbarnevelt-Huygens", label: nil)
        XCTAssertEqual(call.systemTitle, "Suspected spam · Maximiliaan van…")
        XCTAssertLessThanOrEqual(call.systemTitle.count, ReceptionistRules.screenedCallerMax)

        call.contact = nil
        call.number = "+441234567890123"
        XCTAssertEqual(call.systemTitle, "Suspected spam · \(PhoneFormat.display("+441234567890123"))", "a number is whole")
        call.number = nil
        call.withheld = true
        XCTAssertEqual(call.systemTitle, "Suspected spam · Withheld number")

        // A put-through of a labelled call: the label, who, and the reason in what room is left.
        var screened = CallUi(
            callId: "c", direction: .inbound, phase: .ringing, number: "+31201234567", numberLoaded: true, screened: true,
            screenedName: "Jan de Vries", screenedReason: "Offerte", suspectedSpam: true
        )
        XCTAssertEqual(screened.systemTitle, "Suspected spam · Jan de Vries · Offerte")
        screened.screenedReason = "Wil graag de offerte voor de verbouwing bespreken"
        XCTAssertEqual(screened.systemTitle, "Suspected spam · Jan de Vries", "no room for the reason")
        screened.suspectedSpam = false
        XCTAssertEqual(screened.systemTitle, "Jan de Vries · Wil graag de offerte…", "as before without the label")
    }

    /// Recents: the row says it next to the caller, a folded row when any of its calls has it,
    /// and the label never changes how calls fold.
    func testRecentsShowItAndFoldingIgnoresIt() {
        let cal = RecentsCalendar(timeZone: TimeZone(identifier: "Europe/Amsterdam")!, today: Timestamp.parse("2026-12-10T21:00:00Z")!)
        func missed(_ id: String, _ start: String, spam: Bool) -> HistoryEntry {
            HistoryEntry(
                callId: id, direction: "inbound", outcome: "missed", endReason: "caller_cancelled", device: "cleared",
                remote: RemoteParty(number: "+31612345678", presentation: "allowed"), startedAt: start, endedAt: start, suspectedSpam: spam
            )
        }
        let entries = [missed("1", "2026-12-10T20:10:00Z", spam: false), missed("2", "2026-12-10T20:05:00Z", spam: true), missed("3", "2026-12-10T20:00:00Z", spam: false)]
        XCTAssertEqual(RecentsRules.foldHistory(entries, timeZone: cal.timeZone).map { $0.map(\.callId) }, [["1", "2", "3"]], "one row, the label ignored")
        let rows = RecentsRules.sections(entries, selfDeviceId: nil, seenUpTo: nil, calendar: cal, missedOnly: false, fold: true).flatMap(\.rows)
        XCTAssertEqual(rows.count, 1)
        XCTAssertTrue(rows[0].suspectedSpam, "one of its calls has it")
        XCTAssertEqual(rows[0].calls.map(\.suspectedSpam), [false, true, false])
        XCTAssertEqual(rows[0].title, "06 1234 5678", "the number stays")

        let unfolded = RecentsRules.sections(entries, selfDeviceId: nil, seenUpTo: nil, calendar: cal, missedOnly: false, fold: false).flatMap(\.rows)
        XCTAssertEqual(unfolded.map(\.suspectedSpam), [false, true, false])
        let none = RecentsRules.sections([entries[0], entries[2]], selfDeviceId: nil, seenUpTo: nil, calendar: cal, missedOnly: false, fold: true)
        XCTAssertEqual(none.flatMap(\.rows).map(\.suspectedSpam), [false])
    }
}

/// The ringing call (contract 4.19 on iOS): the label reaches CallKit while it rings, and when
/// Link sends the ring to the assistant itself it ends as when another phone sent it.
@MainActor
final class SpamCallTests: XCTestCase {
    nonisolated private static func labelled(_ version: Int64, state: String = "ringing", device: String = "ringing") -> CallView {
        var v = Views.inbound(version, state: state, device: device)
        v.suspectedSpam = true
        if state == "assistant" {
            v.ringExpiresAt = nil
            v.assistant = CallAssistant(answeredAt: Views.created)
        }
        return v
    }

    /// Label only (the setting off, or no assistant): it keeps ringing, and CallKit's line says
    /// so once; the label stays for the rest of the call.
    func testALabelOnARingingCallUpdatesCallKit() async {
        let r = EngineRig()
        await r.ringing()
        let before = r.system.updates.count
        await r.emit(Self.labelled(2))
        XCTAssertEqual(r.engine.call?.phase, .ringing)
        XCTAssertEqual(r.engine.call?.suspectedSpam, true)
        XCTAssertEqual(r.system.updates.count, before + 1)
        XCTAssertEqual(r.system.updates.last?.id, r.uuid)
        XCTAssertEqual(r.system.updates.last?.caller, "Suspected spam · 020 123 4567")
        XCTAssertEqual(r.system.updates.last?.handle, "+31201234567", "the number stays CallKit's handle")
        XCTAssertEqual(r.system.unreportedUpdates, 0)
        XCTAssertTrue(r.system.ended.isEmpty)

        // The same label again changes nothing; a view without it doesn't take it away.
        await r.emit(Self.labelled(3))
        await r.emit(Views.inbound(4))
        XCTAssertEqual(r.system.updates.count, before + 1, "told once")
        XCTAssertEqual(r.engine.call?.suspectedSpam, true)
        XCTAssertTrue(r.logs.all.contains("suspected spam call=\(Views.id)"))
        XCTAssertFalse(r.logs.all.joined().contains("+31201234567"), "never the number")

        // Answered here: the call screen keeps the label.
        r.backend.onAnswer = { id in
            var a = Views.answer(id)
            a.call.suspectedSpam = true
            return a
        }
        r.engine.answer()
        await r.settle()
        XCTAssertEqual(r.engine.call?.phase, .answering)
        XCTAssertEqual(r.engine.call?.suspectedSpam, true)
    }

    /// A ring the app opened from the stream (no push): its view has the label already, so
    /// CallKit's report carries it and needs no update.
    func testARingFromTheStreamIsReportedWithItsLabel() async {
        let r = EngineRig()
        r.engine.setForeground(true)
        await r.settle()
        r.backend.emit(.call(Self.labelled(1)))
        await r.settle()
        XCTAssertEqual(r.system.reported.map(\.caller), ["Suspected spam · 020 123 4567"])
        XCTAssertEqual(r.system.reported.map(\.handle), ["+31201234567"])
        XCTAssertTrue(r.system.updates.isEmpty)
        XCTAssertEqual(r.system.unreportedUpdates, 0, "nothing reaches CallKit before it knows the call")
        XCTAssertEqual(r.engine.call?.suspectedSpam, true)
    }

    /// Link sent the ring to the assistant itself (no phone did): the ring ends exactly as when
    /// another phone pressed Assistant, quietly, with no missed-call notice and without a new
    /// caller line first; the Decline-to-assistant setting changes nothing about it.
    func testLinksOwnSendEndsTheRingAsAnotherPhonesWould() async {
        let r = EngineRig()
        r.engine.declineSendsToAssistant = { true }
        await r.ringing()
        let updates = r.system.updates.count
        await r.emit(Self.labelled(2, device: "assistant"))
        XCTAssertEqual(r.engine.call?.phase, .ended)
        XCTAssertEqual(r.engine.call?.end, CallRules.assistantAnswered)
        XCTAssertEqual(r.engine.call?.suspectedSpam, true, "the ended screen shows it")
        XCTAssertEqual(r.system.ended.map(\.id), [r.uuid])
        XCTAssertEqual(r.system.ended.map(\.reason), [.answeredElsewhere], "not a missed call")
        XCTAssertEqual(r.system.updates.count, updates, "CallKit hears it ended, not a new line")
        XCTAssertTrue(r.notices.missed.isEmpty)
        XCTAssertEqual(r.listener.seen.last?.views.map(\.device), ["assistant"], "the model hears of it")

        // CallKit's own Decline arriving after (the person pressed it as it ended) sends nothing.
        r.engine.performEnd(r.uuid)
        await r.settle()
        XCTAssertEqual(r.backend.count("assistant"), 0)
        XCTAssertEqual(r.backend.count("decline"), 0)

        // Then the assistant answers: nothing more for this phone to do.
        await r.emit(Self.labelled(3, state: "assistant", device: "assistant"))
        XCTAssertEqual(r.system.ended.count, 1)
        await r.advance(CallEngine.endShown)
        XCTAssertNil(r.engine.call)
    }

    /// Decline on this phone races Link's own send: Link answers the phone's send with the view
    /// (a repeat), and nothing is declined.
    func testADeclineRacingLinksOwnSendDeclinesNothing() async {
        let r = EngineRig()
        r.engine.declineSendsToAssistant = { true }
        r.backend.onAssistant = { _, _ in AssistantResponse(call: Self.labelled(2, device: "assistant")) }
        await r.ringing()
        r.engine.end()
        await r.settle()
        XCTAssertEqual(r.engine.call?.end, CallEnd(ReceptionistRules.sent, ReceptionistRules.answeredLine))
        XCTAssertEqual(r.backend.count("assistant"), 1)
        XCTAssertEqual(r.backend.count("decline"), 0)
        // Link's own view of the same send arrives after: the ended call stays as it is.
        await r.emit(Self.labelled(2, device: "assistant"))
        XCTAssertEqual(r.engine.call?.end, CallEnd(ReceptionistRules.sent, ReceptionistRules.answeredLine))

        // Refused instead (any error) while Link's view, on the open app's stream, says it sent
        // the call: still no decline.
        let refused = EngineRig()
        refused.engine.declineSendsToAssistant = { true }
        refused.engine.setForeground(true)
        let gate = Gate()
        refused.backend.onAssistant = { _, _ in
            await gate.wait()
            throw APIError(httpStatus: 409, code: "call_not_ringing")
        }
        await refused.ringing()
        refused.engine.end()
        await yields()
        // Not `emit`: its settle would wait for the send the gate holds.
        refused.backend.emit(.call(Self.labelled(2, device: "assistant")))
        await yields()
        gate.release()
        await refused.settle()
        XCTAssertEqual(refused.backend.count("decline"), 0, "the call moved on: the assistant has it")
    }
}

/// Where the app shows the assistant's call: the bar and its view carry the label.
@MainActor
final class SpamModelTests: XCTestCase {
    func testTheAssistantsCallCarriesTheLabel() throws {
        let r = ModelRig(enrolled: true)
        let view = try LinkJSON.decode(CallView.self, from: try Repo.fixture("call_inbound_spam_assistant.json"))
        r.model.callsSeen([view], all: true)
        XCTAssertEqual(r.model.assistantCall?.suspectedSpam, true)
        XCTAssertEqual(r.model.assistantCall?.text, "The assistant is answering · 06 1234 5678", "the caller stays")
        XCTAssertFalse(String(describing: r.model.assistantCall!).contains("+31612345678"))
        r.model.openAssistantCall(view.callId)
        XCTAssertEqual(r.model.liveCaller?.suspectedSpam, true)
        XCTAssertEqual(r.model.liveCaller?.who, "06 1234 5678")

        let plain = try LinkJSON.decode(CallView.self, from: try Repo.fixture("call_inbound_assistant.json"))
        let other = ModelRig(enrolled: true)
        other.model.callsSeen([plain], all: true)
        XCTAssertEqual(other.model.assistantCall?.suspectedSpam, false)
    }

    /// Settings: shown from Link, sent as its own field, refused for a Link without it.
    func testTheSwitchSavesLikeTheOthers() async throws {
        let r = ModelRig(enrolled: true)
        r.transport.answer("GET /v1/settings", fixture: "settings_response_default.json")
        await r.model.settings.reload()
        XCTAssertEqual(r.model.settings.shownReceptionist?.spamToAssistant, true, "on by default")

        let answer = SettingsResponse(
            version: 1, quietHours: QuietHours(mode: "off"),
            receptionist: Receptionist(enabled: false, answerAfterS: 15, duringQuietHours: true, spamToAssistant: false)
        )
        r.transport.answer("PATCH /v1/settings", body: String(decoding: try LinkJSON.encode(answer), as: UTF8.self))
        XCTAssertNil(r.model.settings.change(ReceptionistChange.spamToAssistant(false)))
        XCTAssertEqual(r.model.settings.pendingReceptionist, .spamToAssistant(false))
        XCTAssertEqual(r.model.settings.shownReceptionist?.spamToAssistant, false, "shown at once")
        await r.settle()
        let sent = r.transport.requests.filter { $0.method == "PATCH" }.compactMap(\.body).map { String(decoding: $0, as: UTF8.self) }
        XCTAssertEqual(sent.count, 1)
        XCTAssertEqual(
            try LinkJSON.decode(SettingsPatchRequest.self, from: Data(sent[0].utf8)),
            SettingsPatchRequest(version: 0, receptionist: ReceptionistPatch(spamToAssistant: false))
        )
        XCTAssertEqual(r.model.settings.receptionist?.spamToAssistant, false)
        XCTAssertNil(r.model.settings.receptionistError)

        // A Link that doesn't send the field: the switch hides, and nothing is sent.
        let older = #"{"version":2,"time_zone":"Europe/Amsterdam","quiet_hours":{"mode":"off","from":"22:00","until":"07:00","active":false},"receptionist":{"enabled":true,"answer_after_s":15,"during_quiet_hours":true,"available":true}}"#
        r.transport.answer("GET /v1/settings", body: older)
        await r.model.settings.reload()
        XCTAssertNotNil(r.model.settings.shownReceptionist)
        XCTAssertNil(r.model.settings.shownReceptionist?.spamToAssistant)
        XCTAssertNotNil(r.model.settings.change(ReceptionistChange.spamToAssistant(true)))
        await r.settle()
        XCTAssertEqual(r.transport.requests.filter { $0.method == "PATCH" }.count, 1, "never sent to that Link")
    }
}

/// Races that Link's own send to the assistant (about a second into the ring) makes likely: the
/// ring, CallKit and the server crossing each other. One test per review finding.
@MainActor
final class SpamRaceTests: XCTestCase {
    nonisolated private static func labelled(_ version: Int64, state: String = "assistant", device: String = "assistant") -> CallView {
        var v = Views.inbound(version, state: state, device: device)
        v.suspectedSpam = true
        v.transcribe = false
        if state == "assistant" {
            v.ringExpiresAt = nil
            v.assistant = CallAssistant(answeredAt: Views.created)
        }
        return v
    }

    /// The rule: a view that already stopped this ring ends a late push at once; a put-through
    /// rings anew after the assistant had the call, until a view of its own ring stops it.
    func testALatePushForARingThatIsOverIsEndedAtOnce() {
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        let first = VoIPPush(callId: Views.id, expiresAt: now.addingTimeInterval(30), sentAt: now)
        let putThrough = VoIPPush(callId: Views.id, expiresAt: now.addingTimeInterval(30), sentAt: now, screened: true)
        func decide(_ p: VoIPPush, _ v: CallView?) -> VoIPPushAction {
            VoIPPushPolicy.decide(p, firstTime: true, currentCallId: nil, lineBusy: false, enrolled: true, now: now, latest: v)
        }
        XCTAssertEqual(decide(first, nil), .ring)
        XCTAssertEqual(decide(first, Views.inbound(1)), .ring)
        XCTAssertEqual(decide(first, Self.labelled(3)), .reportAndEnd(.answeredElsewhere), "with the assistant")
        XCTAssertEqual(decide(first, Self.labelled(3, state: "ringing")), .reportAndEnd(.answeredElsewhere), "the assistant connecting")
        XCTAssertEqual(decide(first, Views.inbound(3, state: "connected", device: "answered_elsewhere")), .reportAndEnd(.answeredElsewhere))
        XCTAssertEqual(decide(first, Views.inbound(3, state: "ended", device: "cleared", reason: "caller_cancelled")), .reportAndEnd(.remoteEnded))
        XCTAssertEqual(decide(first, Views.inbound(3, state: "assistant", device: "assistant", id: Views.other)), .ring, "another call's view")
        XCTAssertEqual(decide(putThrough, Self.labelled(3)), .ring, "the assistant puts the caller through")
        XCTAssertEqual(decide(putThrough, Views.inbound(4, state: "screening", device: "ringing")), .ring)
        XCTAssertEqual(decide(putThrough, Views.inbound(5, state: "screening", device: "answered_elsewhere")), .reportAndEnd(.answeredElsewhere))
        XCTAssertEqual(decide(putThrough, Views.inbound(5, state: "ended", device: "cleared", reason: "caller_cancelled")), .reportAndEnd(.remoteEnded))
        // Second review, finding 6: the screening finished, or another phone connected the call.
        var back = Views.inbound(6, state: "assistant", device: "assistant")
        back.assistant = CallAssistant(answeredAt: Views.created, screening: AssistantScreening(callerName: nil, reason: nil))
        XCTAssertEqual(decide(putThrough, back), .reportAndEnd(.answeredElsewhere), "back with the assistant")
        var connected = Views.inbound(6, state: "connected", device: "answered_elsewhere")
        connected.assistant = back.assistant
        XCTAssertEqual(decide(putThrough, connected), .reportAndEnd(.answeredElsewhere), "another phone took the put-through")
        // Final check, finding 2: before the put-through, another phone's pick-up can fail and give
        // the call back to the assistant, which then puts it through: the push is newer, and rings.
        var pickedUp = Views.inbound(6, state: "answering", device: "answered_elsewhere")
        pickedUp.assistant = CallAssistant(answeredAt: Views.created)
        XCTAssertEqual(decide(putThrough, pickedUp), .ring)
        XCTAssertEqual(decide(first, Views.inbound(6, state: "connected", device: "answered_elsewhere")), .reportAndEnd(.answeredElsewhere))
        XCTAssertEqual(decide(first, Views.inbound(4, state: "screening", device: "ringing")), .reportAndEnd(.answeredElsewhere), "its put-through rings")
    }

    /// Finding 1: Link open, the stream says Link sent the call to the assistant, then the
    /// call's delayed push arrives. CallKit gets the report PushKit demands and its end at
    /// once, as answered elsewhere: no ringing, no missed call.
    func testADelayedPushAfterTheStreamSaidTheAssistantHasItNeverRings() async {
        let r = EngineRig()
        r.engine.setForeground(true)
        await r.settle()
        r.backend.emit(.hello(HelloEvent(deviceId: r.backend.deviceId, serverTime: Views.created, activeCalls: [Self.labelled(3)])))
        await r.settle()
        r.push()
        XCTAssertEqual(r.system.reported.map(\.id), [r.uuid], "reported before the handler returns")
        XCTAssertEqual(r.completions, 1)
        XCTAssertEqual(r.system.ended.map(\.reason), [.answeredElsewhere])
        XCTAssertNotEqual(r.engine.call?.phase, .ringing)
        await r.advance(60.1)
        XCTAssertTrue(r.notices.missed.isEmpty)
        XCTAssertEqual(r.system.ended.count, 1)
        XCTAssertEqual(r.backend.count("decline"), 0)
    }

    /// Finding 3: the stream ends the first ring (the assistant has the call), the put-through
    /// rings under its own CallKit id, then CallKit's late End for the first ring arrives. It
    /// belongs to the first ring only: the put-through rings on, nothing is declined, and its
    /// own end still reaches CallKit.
    func testALateEndOfTheFirstRingLeavesThePutThroughRinging() async {
        let r = EngineRig()
        r.engine.setForeground(true)
        await r.ringing()
        await r.emit(Self.labelled(2, state: "ringing"))
        await r.emit(Self.labelled(3))
        XCTAssertEqual(r.system.ended.last?.id, r.uuid)
        r.engine.receivePush(.ok(VoIPPush(callId: Views.id, expiresAt: r.clock.now.addingTimeInterval(20), sentAt: r.clock.now, screened: true))) {}
        await r.settle()
        let putThrough = ScreenedRing.uuid(r.uuid)
        XCTAssertEqual(r.engine.call?.phase, .ringing)
        XCTAssertEqual(r.system.reported.last?.id, putThrough)
        XCTAssertEqual(r.engine.call?.suspectedSpam, true, "the put-through rings with the label it had")
        XCTAssertTrue(r.system.reported.last?.caller.hasPrefix(SpamRules.label) == true)

        r.system.endAction(r.uuid)
        let answered = await r.engine.performAnswer(r.uuid)
        await r.settle()
        XCTAssertFalse(answered, "a late Answer for the first ring answers nothing either")
        XCTAssertEqual(r.engine.call?.phase, .ringing)
        XCTAssertEqual(r.backend.count("decline"), 0)
        XCTAssertEqual(r.backend.count("answer"), 0)

        await r.emit(Views.inbound(6, state: "screening", device: "answered_elsewhere"))
        XCTAssertEqual(r.engine.call?.phase, .ended)
        XCTAssertEqual(r.system.ended.last?.id, putThrough, "CallKit is told the put-through ended")
        XCTAssertEqual(r.system.ended.last?.reason, .answeredElsewhere)
    }

    /// Finding 5: Answer pressed as Link sends the call to the assistant. The answer is refused
    /// (`409 invalid_call_state`); the call ends quietly as the assistant's, never as an error,
    /// whether the takeover's view comes before the refusal or only after it.
    func testAnAnswerAsLinkTakesTheCallEndsQuietly() async {
        for viewFirst in [true, false] {
            let r = EngineRig()
            let gate = Gate()
            r.backend.onAnswer = { _ in
                await gate.wait()
                throw APIError(httpStatus: 409, code: "invalid_call_state")
            }
            r.backend.onCall = { _ in Self.labelled(2, state: "ringing") }
            await r.ringing()
            r.engine.answer()
            await yields()
            XCTAssertEqual(r.engine.call?.phase, .answering)
            if viewFirst {
                r.backend.emit(.call(Self.labelled(2, state: "ringing")))
                await yields()
            }
            gate.release()
            await r.settle()
            XCTAssertEqual(r.engine.call?.phase, .ended, "view first: \(viewFirst)")
            XCTAssertEqual(r.engine.call?.end, CallRules.assistantAnswered, "view first: \(viewFirst)")
            XCTAssertEqual(r.system.ended.last?.reason, .answeredElsewhere, "view first: \(viewFirst)")
            XCTAssertEqual(r.system.answerResults, [false])
            XCTAssertTrue(r.notices.missed.isEmpty)
            XCTAssertEqual(r.backend.count("call") > 0, !viewFirst, "the view is read only when it hadn't come")
        }

        // Any other refusal is still an error.
        let r = EngineRig()
        r.backend.onAnswer = { _ in throw APIError(httpStatus: 409, code: "invalid_call_state") }
        r.backend.onCall = { _ in Views.inbound(1) }
        await r.ringing()
        r.engine.answer()
        await r.settle()
        XCTAssertEqual(r.engine.call?.end?.title, "Couldn't connect the call")
        XCTAssertEqual(r.system.ended.last?.reason, .failed)
    }

    func testAnswerRefusedWhileAssistantIsWaitingForAsterisk() async {
        let r = EngineRig()
        await r.ringing()
        let before = r.backend.count("call")
        r.backend.onAnswer = { _ in throw APIError(httpStatus: 409, code: "invalid_call_state") }
        r.backend.onCall = { [weak backend = r.backend] _ in
            backend?.count("call") == before + 1 ? Views.inbound(1) : Self.labelled(2)
        }
        r.engine.answer()
        await r.settle()
        XCTAssertEqual(r.backend.count("call"), before + 2)
        XCTAssertEqual(r.backend.count("answer"), 1)
        XCTAssertEqual(r.engine.call?.end, CallRules.assistantAnswered)
        XCTAssertEqual(r.system.ended.last?.reason, .answeredElsewhere)
        XCTAssertEqual(r.system.answerResults, [false])
        XCTAssertTrue(r.notices.missed.isEmpty)
    }

    /// Finding 7: End pressed on CallKit's screen during a call; the label's view arrives while
    /// SIP shuts down. CallKit ended that call: it gets no new caller line.
    func testNoCallKitUpdateAfterCallKitEndedTheCall() async {
        let r = EngineRig()
        await r.connected()
        let before = r.system.updates.count
        r.system.endAction(r.uuid)
        await r.emit(Self.labelled(5, state: "connected", device: "answered"))
        XCTAssertEqual(r.system.updates.count, before)
        XCTAssertEqual(r.system.updatesAfterEnd, 0)
    }

    /// Finding 8: Pick up on the assistant's labelled call keeps the label, on Link's screen and
    /// on CallKit's.
    func testAPickUpKeepsTheLabel() async {
        let r = EngineRig()
        let gate = Gate()
        r.backend.onPickup = { _ in
            await gate.wait()
            throw APIError(httpStatus: 409, code: "invalid_call_state")
        }
        XCTAssertNil(r.engine.pickUp(Self.labelled(3)))
        for _ in 0..<20 where r.system.started.isEmpty { await yields() }
        XCTAssertEqual(r.engine.call?.suspectedSpam, true)
        XCTAssertEqual(r.system.started.last?.caller, "Suspected spam · 020 123 4567")
        XCTAssertEqual(r.system.started.last?.handle, "+31201234567")
        gate.release()
        await r.settle()
    }
}

/// The model's side of the races: Recents and the Settings switch.
@MainActor
final class SpamRaceModelTests: XCTestCase {
    /// Final check: a Recents read of the phone that signed out answers `401` after this phone
    /// enrolled again. It belongs to the old enrollment: the new one stays.
    func testAnOldRecentsReadsRefusalKeepsTheNewEnrollment() async throws {
        let r = ModelRig(enrolled: true)
        let gate = Gate()
        let path = "GET /v1/history"
        r.transport.hold(path, until: gate)
        let older = Task { @MainActor in await r.model.refreshRecents() }
        for _ in 0..<200 where !r.paths().contains(path) { await Task.yield() }
        guard r.paths().contains(path) else {
            gate.release()
            return XCTFail("the first read never started")
        }
        r.model.signOutHere()
        let newId = "4d5e6f70-8192-4a3b-8c4d-5e6f708192a3"
        let enrolled = String(decoding: try Repo.fixture("enroll_response.json"), as: UTF8.self)
            .replacingOccurrences(of: ModelRig.credentials.deviceId, with: newId)
        r.transport.answer("POST /v1/enroll", status: 201, body: enrolled)
        r.emptyHistory()
        let failed = await r.model.enroll(EnrollTarget(apiBase: ModelRig.credentials.apiBase, code: "7KQ4MZ2X9TPH", pin: ModelRig.credentials.pin))
        XCTAssertNil(failed)
        await r.settle()
        XCTAssertEqual(r.paths().filter { $0 == path }.count, 2, "the new enrollment read Recents itself")
        r.transport.answer(path, status: 401, body: #"{"error":{"code":"unauthorized","message":"x"}}"#)
        gate.release()
        await older.value
        await r.settle()
        XCTAssertTrue(r.model.enrolled)
        XCTAssertFalse(r.model.signedOutByServer)
        XCTAssertEqual(r.model.credentials?.deviceId, newId)
    }

    /// Finding 6: two Recents reads overlap; the older one finishes last. The newer one, with the
    /// label Link added after the call, stays: on screen and in the cache.
    func testAnOlderRecentsReadNeverWins() async throws {
        let r = ModelRig(enrolled: true)
        let gate = Gate()
        let path = "GET /v1/history"
        r.transport.hold(path, until: gate)
        let older = Task { @MainActor in await r.model.refreshRecents() }
        for _ in 0..<200 where !r.paths().contains(path) { await Task.yield() }
        guard r.paths().contains(path) else {
            gate.release()
            return XCTFail("the first read never started")
        }
        r.transport.answer(path, fixture: "history_response_spam.json")
        await r.model.refreshRecents()
        XCTAssertEqual(r.model.recents.entries.first?.suspectedSpam, true)
        XCTAssertTrue(r.model.recents.refreshing, "the older read is still on its way")
        let unlabelled = String(decoding: try Repo.fixture("history_response_spam.json"), as: UTF8.self)
            .replacingOccurrences(of: ",\n      \"suspected_spam\": true", with: "")
        XCTAssertFalse(unlabelled.contains("suspected_spam\": true"))
        r.transport.answer(path, body: unlabelled)
        gate.release()
        await older.value
        XCTAssertEqual(r.model.recents.entries.first?.suspectedSpam, true, "the newer read stays")
        XCTAssertEqual(r.cache.load()?.entries.first?.suspectedSpam, true, "and in the cache")
        XCTAssertFalse(r.model.recents.refreshing)

        // A read after both shows what Link has now.
        r.transport.answer(path, body: unlabelled)
        await r.model.refreshRecents()
        XCTAssertEqual(r.model.recents.entries.first?.suspectedSpam, false)
    }

    /// Low: the switch's change on its way, then Settings read again from a Link that no longer
    /// sends the field (rolled back): the switch hides, and the change isn't sent again.
    func testTheSwitchHidesWhenLinkStopsSendingIt() async throws {
        let r = ModelRig(enrolled: true)
        let gate = Gate()
        r.transport.answer("GET /v1/settings", fixture: "settings_response_default.json")
        await r.model.settings.reload()
        XCTAssertNotNil(r.model.settings.shownReceptionist?.spamToAssistant)
        r.transport.hold("PATCH /v1/settings", until: gate)
        r.transport.answer("PATCH /v1/settings", status: 409, fixture: "error_settings_changed.json")
        XCTAssertNil(r.model.settings.change(ReceptionistChange.spamToAssistant(false)))
        for _ in 0..<300 where !r.paths().contains("PATCH /v1/settings") { await Task.yield() }
        XCTAssertEqual(r.model.settings.shownReceptionist?.spamToAssistant, false, "shown at once")
        let older = #"{"version":2,"time_zone":"Europe/Amsterdam","quiet_hours":{"mode":"off","from":"22:00","until":"07:00","active":false},"receptionist":{"enabled":true,"answer_after_s":15,"during_quiet_hours":true,"available":true}}"#
        r.transport.answer("GET /v1/settings", body: older)
        await r.model.settings.reload()
        XCTAssertNil(r.model.settings.receptionist?.spamToAssistant)
        XCTAssertNil(r.model.settings.shownReceptionist?.spamToAssistant, "no switch")
        r.transport.answer("GET /v1/settings", body: older)
        gate.release()
        await r.settle()
        XCTAssertNil(r.model.settings.shownReceptionist?.spamToAssistant)
        XCTAssertEqual(r.paths().filter { $0 == "PATCH /v1/settings" }.count, 1)
    }
}
