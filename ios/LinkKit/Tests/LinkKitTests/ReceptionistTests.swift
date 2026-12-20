import Foundation
import XCTest
@testable import LinkKit

/// The receptionist (contract 4.12, 4.16 and 5.6): the vectors shared with Go and Android, the
/// fixtures, Recents and the person page, the words, and that nothing the caller told the
/// assistant ever prints.
final class ReceptionistRulesTests: XCTestCase {
    private struct Vectors: Decodable {
        struct Refusal: Decodable {
            var status: Int
            var code: String
            var field: String
        }

        struct PatchCase: Decodable {
            var about: String
            var stored: Receptionist
            var patch: ReceptionistPatch?
            var want: Receptionist?
            var error: Refusal?
            var notice: String?
        }

        enum CodingKeys: String, CodingKey {
            case patchCases = "patch_cases"
        }

        var patchCases: [PatchCase]
    }

    /// Every `patch_cases` vector: the merge, its checks, and the notice the other phones get.
    func testThePatchVectors() throws {
        let vectors = try LinkJSON.decode(Vectors.self, from: try Repo.data("server/callsvc/contract/testdata/receptionist_rules.json"))
        XCTAssertGreaterThanOrEqual(vectors.patchCases.count, 18)
        for c in vectors.patchCases {
            XCTAssertTrue((c.want == nil) != (c.error == nil), "\(c.about): exactly one of want and error")
            switch ReceptionistRules.merge(c.stored, c.patch) {
            case .success(let merged):
                XCTAssertEqual(merged, c.want, c.about)
                XCTAssertNil(c.error, "\(c.about): should be refused on \(c.error?.field ?? "")")
                XCTAssertEqual(ReceptionistRules.notice(c.stored, merged)?.rawValue, c.notice, c.about)
            case .failure(let refusal):
                XCTAssertEqual(c.error?.status, 422, c.about)
                XCTAssertEqual(c.error?.code, "invalid_field", c.about)
                XCTAssertEqual(refusal.field, c.error?.field, c.about)
                XCTAssertNil(c.notice, c.about)
            }
        }
    }

    /// The voices: Link's list, the default first, and the default for a server older than the voice.
    func testTheVoices() throws {
        XCTAssertEqual(ReceptionistRules.voices, ["cedar"])
        XCTAssertEqual(ReceptionistRules.voices.first, ReceptionistRules.defaultVoice)
        for id in ["", "CEDAR", "cedar ", "nl-nl-concierge-2", "marin"] {
            XCTAssertFalse(ReceptionistRules.validVoice(id), id)
        }
        let older = try LinkJSON.decode(Receptionist.self, from: Data(#"{"enabled":true,"answer_after_s":15,"during_quiet_hours":true}"#.utf8))
        XCTAssertEqual(older.voice, ReceptionistRules.defaultVoice)
        struct Voices: Decodable { struct Voice: Decodable { var id: String }; var voices: [Voice] }
        XCTAssertEqual(try LinkJSON.decode(Voices.self, from: try Repo.fixture("assistant_voices_response.json")).voices.map(\.id), ReceptionistRules.voices)
        XCTAssertEqual(SettingsRefusal(field: ReceptionistRules.voiceField, reason: .voice).message, "Link can't use that voice.")
    }

    func testTheSettingsFixtures() throws {
        let s = try LinkJSON.decode(SettingsResponse.self, from: try Repo.fixture("settings_response.json"))
        XCTAssertEqual(s.receptionist, Receptionist(enabled: true, answerAfterS: 12, duringQuietHours: false, available: true, spamToAssistant: false))
        let fresh = try LinkJSON.decode(SettingsResponse.self, from: try Repo.fixture("settings_response_default.json"))
        XCTAssertEqual(
            fresh.receptionist, Receptionist(enabled: false, answerAfterS: 15, duringQuietHours: true, spamToAssistant: true),
            "a new server: off, 15 s, suspected spam to the assistant"
        )
        // A server from before the receptionist: the group is absent, and the section hides.
        let older = try LinkJSON.decode(SettingsResponse.self, from: Data("""
            {"version":3,"time_zone":"Europe/Amsterdam","quiet_hours":{"mode":"off","from":"22:00","until":"07:00","active":false},
             "transcripts":{"enabled":false}}
            """.utf8))
        XCTAssertNil(older.receptionist)
        XCTAssertFalse(String(decoding: try LinkJSON.encode(older), as: UTF8.self).contains("receptionist"))
    }

    /// Each control sends its own field alone; an older Link refuses as unreachable would.
    func testAChangeIsOneField() throws {
        XCTAssertEqual(
            String(decoding: try LinkJSON.encode(SettingsChange.receptionist(.enabled(true)).request(version: 4)), as: UTF8.self),
            #"{"receptionist":{"enabled":true},"version":4}"#
        )
        XCTAssertEqual(
            String(decoding: try LinkJSON.encode(SettingsChange.receptionist(.duringQuietHours(false)).request(version: 4)), as: UTF8.self),
            #"{"receptionist":{"during_quiet_hours":false},"version":4}"#
        )
        let on = SettingsResponse(version: 1, quietHours: QuietHours(mode: "off"), receptionist: Receptionist(enabled: true, answerAfterS: 15, duringQuietHours: true))
        XCTAssertTrue(SettingsChange.receptionist(.answerAfter(15)).unchanged(on: on))
        XCTAssertFalse(SettingsChange.receptionist(.answerAfter(16)).unchanged(on: on))
        if case .failure(let refusal) = SettingsChange.receptionist(.answerAfter(25)).merged(into: on) {
            XCTAssertEqual(refusal.field, "receptionist.answer_after_s")
            XCTAssertEqual(refusal.message, "Link can't use that delay.")
        } else {
            XCTFail("25 s is refused")
        }
        let older = SettingsResponse(version: 1, quietHours: QuietHours(mode: "off"))
        if case .success = SettingsChange.receptionist(.enabled(true)).merged(into: older) { XCTFail("an older Link has no section") }
        XCTAssertEqual(ReceptionistRules.delays, Array(10...20))
    }

    func testCallStatesAndPushes() throws {
        let assistant = try LinkJSON.decode(CallView.self, from: try Repo.fixture("call_inbound_assistant.json"))
        XCTAssertTrue(CallRules.stopsRinging(assistant))
        XCTAssertEqual(CallRules.end(of: assistant), CallRules.assistantAnswered)
        XCTAssertEqual(CallRules.end(of: assistant, screened: true), CallRules.assistantBack)
        XCTAssertFalse(CallRules.assistantAnswered.missed, "never a missed-call alarm")
        XCTAssertEqual(CallRules.systemReason(of: assistant), .answeredElsewhere)
        let screening = try LinkJSON.decode(CallView.self, from: try Repo.fixture("call_inbound_screening.json"))
        XCTAssertFalse(CallRules.stopsRinging(screening), "a screened call rings")
        XCTAssertEqual(CallRules.phase(of: screening), .ringing)
        XCTAssertFalse(String(describing: screening).contains("Jan"), "a call view never prints the caller's name")
        XCTAssertFalse(String(describing: screening).contains("offerte"), "nor the reason")

        guard case .ok(let screened) = VoIPPushParser.parse(json: try Repo.fixture("push_apns_incoming_screened.json")),
              case .ok(let first) = VoIPPushParser.parse(json: try Repo.fixture("push_apns_incoming.json"))
        else { return XCTFail("pushes unusable") }
        XCTAssertTrue(screened.screened)
        XCTAssertFalse(first.screened)
        XCTAssertEqual(screened.dedupeKey, "3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70:screened|call.incoming")
        XCTAssertEqual(first.dedupeKey, PushDedupe.key(callId: first.callId))
        let id = UUID(uuidString: screened.callId)!
        XCTAssertNotEqual(screened.uuid, id, "a new CallKit call")
        XCTAssertEqual(ScreenedRing.uuid(screened.uuid), id, "made from the call id and back")
        XCTAssertEqual(screened.uuid, ScreenedRing.uuid(id))
        // Other senders' spellings of the flag.
        func parsed(_ flag: Any?) -> Bool {
            var p: [String: Any] = ["v": 1, "kind": "call.incoming", "call_id": "3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70", "expires_at": 1000]
            p["screened"] = flag
            guard case .ok(let push) = VoIPPushParser.parse(p) else { return false }
            return push.screened
        }
        XCTAssertTrue(parsed(true))
        XCTAssertTrue(parsed("1"))
        XCTAssertTrue(parsed("true"))
        XCTAssertFalse(parsed(false))
        XCTAssertFalse(parsed("0"))
        XCTAssertFalse(parsed(nil))
    }

    func testTheMessageAlert() throws {
        let json = try XCTUnwrap(try JSONSerialization.jsonObject(with: try Repo.fixture("push_apns_assistant_message.json")) as? [String: Any])
        let alert = try XCTUnwrap((json["aps"] as? [String: Any])?["alert"] as? [String: String])
        XCTAssertEqual(alert["title"], ReceptionistRules.alertTitle)
        XCTAssertEqual(alert["body"], ReceptionistRules.alertBody)
        XCTAssertEqual(AlertPush.parse(json), .assistantMessage(callId: "7c8d9e0f-1a2b-4c3d-8e4f-5a6b7c8d9e0f"))
        XCTAssertNil(AlertPush.parse(["v": 1, "kind": "assistant.message"]), "no call id: nothing to open")
        XCTAssertNil(AlertPush.parse(["v": 1, "kind": "assistant.message", "call_id": "not-a-call"]))
        XCTAssertFalse(AlertPush.assistantMessage(callId: "x").quiet)
        XCTAssertEqual(ServerChange.receptionistOn.alertText?.title, "Assistant on")
        XCTAssertEqual(ServerChange.receptionistOff.alertText?.body, "Changed on another phone. Calls you don't pick up go to voicemail again.")
        XCTAssertFalse(ServerChange.receptionistOn.aboutPhones)
    }

    func testRecentsRows() throws {
        let cal = RecentsCalendar(timeZone: TimeZone(identifier: "Europe/Amsterdam")!, today: date("2026-12-10T12:00:00Z"))
        let entries = try LinkJSON.decode(HistoryResponse.self, from: try Repo.fixture("history_response_assistant.json")).entries
        let names = ContactNames([ContactCard(id: "a", name: "Anna de Vries", phones: [ContactPhone("06 1234 5678", label: "Mobile")])])

        let message = RecentsRules.row(entries[0], selfDeviceId: nil, seenUpTo: nil, calendar: cal, names: names)
        XCTAssertEqual(message.icon, .assistant)
        XCTAssertEqual(message.title, "Anna de Vries", "the number's contact, as for any call")
        XCTAssertEqual(message.subtitle, "Message from Jan de Vries · 21:58")
        XCTAssertEqual(message.summary, "Message from Jan de Vries · Mobile")
        XCTAssertEqual(message.detail, "Today, 21:58 · the assistant took a message")
        XCTAssertTrue(message.urgent)
        XCTAssertFalse(message.missed, "not a missed call")
        XCTAssertFalse(message.unseen)
        XCTAssertEqual(message.calls.map(\.assistant), [.message])
        XCTAssertEqual(message.calls.first?.detailButton, "Read message")
        XCTAssertEqual(message.transcript, .ready)

        let put = RecentsRules.row(entries[1], selfDeviceId: nil, seenUpTo: nil, calendar: cal)
        XCTAssertEqual(put.icon, .incoming)
        XCTAssertEqual(put.subtitle, "Put through · Answered on Galaxy Z Fold8 · 21:55 · 2 min")
        XCTAssertEqual(put.detail, "Today, 21:55 · talked 2 min · put through by the assistant")
        XCTAssertFalse(put.urgent)
        XCTAssertEqual(put.calls.first?.line, "21:55 · talked 2 min · put through by the assistant")
        XCTAssertEqual(put.calls.first?.detailButton, "Assistant", "no transcript, still a detail")
        XCTAssertTrue(put.calls.first?.hasDetail == true)

        func entry(_ id: String, _ outcome: String, message: AssistantMessage? = nil, start: String) -> HistoryEntry {
            HistoryEntry(
                callId: id, direction: "inbound", outcome: "assistant", endReason: outcome == "failed" ? "assistant_failed" : "assistant", device: "assistant",
                remote: RemoteParty(number: "+31612345678", presentation: "allowed"), startedAt: start, endedAt: "2026-12-10T18:40:00Z",
                assistant: HistoryAssistant(answeredAt: start, outcome: outcome, message: message)
            )
        }
        let folded = RecentsRules.row(
            [
                entry("a", "no_message", start: "2026-12-10T18:35:00Z"),
                entry("b", "message", message: AssistantMessage(reason: "Bel terug", urgent: true), start: "2026-12-10T18:30:00Z"),
                entry("c", "failed", start: "2026-12-10T18:20:00Z"),
            ],
            selfDeviceId: nil, seenUpTo: nil, calendar: cal
        )
        XCTAssertEqual(folded.subtitle, "No message · 19:35")
        XCTAssertTrue(folded.urgent, "an urgent message on any of its calls")
        XCTAssertEqual(folded.calls.map(\.line), [
            "19:35 · the assistant answered, no message", "19:30 · the assistant took a message", "19:20 · the assistant stopped working",
        ])
        XCTAssertEqual(folded.calls.map(\.detailButton), ["Assistant", "Read message", "Assistant"])
        XCTAssertEqual(ReceptionistRules.outcome(HistoryAssistant(answeredAt: "x", outcome: "message", message: AssistantMessage(callerName: " ", reason: "r"))), "Message")
        XCTAssertEqual(ReceptionistRules.outcome(HistoryAssistant(answeredAt: "x", outcome: "failed")), "Assistant failed")
        XCTAssertEqual(ReceptionistRules.outcome(HistoryAssistant(answeredAt: "x", outcome: "transferred")), "Assistant", "an outcome a newer server adds")
        // A failed or older call still has no detail.
        XCTAssertNil(RecentCall(callId: "x", line: "").detailButton)
        XCTAssertEqual(RecentCall(callId: "x", line: "", transcript: .pending, assistant: .noMessage).detailButton, "Transcribing…")
    }

    func testThePersonPage() throws {
        let cal = RecentsCalendar(timeZone: TimeZone(identifier: "Europe/Amsterdam")!, today: date("2026-12-10T12:00:00Z"))
        let entries = try LinkJSON.decode(HistoryResponse.self, from: try Repo.fixture("history_response_assistant.json")).entries
        let items = PersonRules.timeline(numbers: ["+31612345678", "+31201234567"], history: entries, messages: [], selfDeviceId: nil, calendar: cal)
        XCTAssertEqual(items.map(\.title), ["Message from Jan de Vries", "Incoming call · 2 min"])
        XCTAssertEqual(items.map(\.detail), ["The assistant answered", "Put through · Answered on Galaxy Z Fold8"])
        XCTAssertEqual(items.map(\.kind), [.call(.assistant), .call(.incoming)])
        XCTAssertEqual(items.map(\.urgent), [true, false])
        XCTAssertEqual(items.map(\.opensDetail), [true, true])
        XCTAssertEqual(items.map(\.missed), [false, false])
    }

    func testWords() {
        let on = Receptionist(enabled: true, answerAfterS: 12, duringQuietHours: true)
        XCTAssertEqual(ReceptionistRules.switchLine(on), "Answers calls you don't pick up after 12\u{00A0}s")
        XCTAssertEqual(ReceptionistRules.switchLine(ReceptionistRules.defaultReceptionist), "Off: calls you don't pick up go to voicemail")
        // The same words as Android's: callers' voices go to OpenAI, Dutch unless the caller
        // speaks another language, never Alex, and Link keeps the message and transcript even
        // with Transcripts off (contract 4.16).
        XCTAssertEqual(
            ReceptionistRules.how,
            "When you don't answer, an assistant answers for you. "
                + "Callers talk to OpenAI, so their voices go to OpenAI. "
                + "It speaks Dutch unless the caller uses another language, says it's your assistant and never pretends to be you. "
                + "It takes a message or puts the caller through. "
                + "Link keeps the message and a transcript of each call it answers, even with Transcripts off."
        )
        XCTAssertTrue(ReceptionistRules.answerAfterLine.contains("30 s"))
        XCTAssertEqual(ReceptionistRules.quietHoursLine(on), "Answers at once while quiet hours apply. Its messages then wait in Recents without a notification.")
        XCTAssertEqual(ReceptionistRules.callbackDisplay("0612345678"), "06 1234 5678")
        XCTAssertEqual(ReceptionistRules.callbackDisplay("+31201234567"), "020 123 4567")
        XCTAssertEqual(CallRules.reasonText(.assistant), "the assistant answered")
        // assistant_failed (contract 4.16): before the assistant answered it couldn't answer (the
        // call is missed, with no promise of voicemail); after, it stopped working.
        XCTAssertEqual(CallRules.reasonText(.assistantFailed), "the assistant couldn't answer")
        XCTAssertEqual(CallRules.reasonText(.assistantFailed, assistantAnswered: true), "the assistant stopped working")
        XCTAssertEqual(CallRules.reasonText(.declined), "declined", "a real decline stays a decline")
    }

    /// The detail's message: a message's fields only for outcome `message`, blank ones left out.
    func testTheDetail() {
        let m = AssistantMessage(callerName: "Jan de Vries", reason: "Offerte", callbackNumber: "0612345678", urgent: true)
        XCTAssertEqual(
            AssistantDetail(HistoryAssistant(answeredAt: "2026-12-10T20:58:25Z", outcome: "message", message: m)),
            AssistantDetail(
                title: "The assistant took a message", urgent: true, name: "Jan de Vries", reason: "Offerte",
                callbackNumber: "0612345678", callbackDisplay: "06 1234 5678", message: true
            )
        )
        let blank = AssistantMessage(callerName: " ", reason: "", callbackNumber: "  ")
        XCTAssertEqual(
            AssistantDetail(HistoryAssistant(answeredAt: "2026-12-10T20:58:25Z", outcome: "message", message: blank)),
            AssistantDetail(title: "The assistant took a message", message: true)
        )
        // A number Link won't call says why under it.
        let premium = AssistantMessage(callerName: "Jan de Vries", callbackNumber: "0900 1234567")
        let refused = AssistantDetail(HistoryAssistant(answeredAt: "2026-12-10T20:58:25Z", outcome: "message", message: premium))
        XCTAssertNotNil(refused.callbackDisplay, "still shown as the caller gave it")
        XCTAssertEqual(refused.callbackRefused, "Premium-rate numbers can't be called from Link.")
        XCTAssertNil(AssistantDetail(HistoryAssistant(answeredAt: "2026-12-10T20:58:25Z", outcome: "message", message: m)).callbackRefused)
        XCTAssertEqual(
            AssistantDetail(HistoryAssistant(answeredAt: "2026-12-10T20:58:25Z", outcome: "put_through", message: m)),
            AssistantDetail(title: "The assistant put the call through"), "a message only with outcome message"
        )
        XCTAssertEqual(AssistantDetail(HistoryAssistant(answeredAt: "2026-12-10T20:58:25Z", outcome: "failed")).title, "The assistant stopped working")
        XCTAssertEqual(AssistantDetail(HistoryAssistant(answeredAt: "2026-12-10T20:58:25Z", outcome: "later")).title, "The assistant answered")
    }

    /// Nothing the caller told the assistant prints: not in a description, so never in a log.
    func testNothingPrints() {
        let m = AssistantMessage(callerName: "Jan de Vries", reason: "Offerte", callbackNumber: "0612345678", urgent: true)
        let a = HistoryAssistant(answeredAt: "2026-12-10T20:58:25Z", outcome: "message", message: m)
        let c = CallAssistant(answeredAt: "2026-12-10T20:58:25Z", screening: AssistantScreening(callerName: "Jan de Vries", reason: "Offerte"))
        for text in [String(describing: m), String(describing: a), String(describing: c), String(describing: AssistantDetail(a))] {
            XCTAssertFalse(text.contains("Jan"), text)
            XCTAssertFalse(text.contains("Offerte"), text)
            XCTAssertFalse(text.contains("0612345678"), text)
        }
        let banner = AssistantCallUi(callId: "c", number: "+31612345678", contact: ContactMatch(name: "Anna de Vries"))
        XCTAssertEqual(banner.text, "The assistant is answering · Anna de Vries")
        XCTAssertFalse(String(describing: banner).contains("Anna"))
        XCTAssertFalse(String(describing: banner).contains("+31612345678"))
        XCTAssertEqual(AssistantCallUi(callId: "c", withheld: true).who, "Withheld number")
        XCTAssertEqual(AssistantCallUi(callId: "c", number: "+31201234567").who, "020 123 4567")
    }
}

@MainActor
final class ReceptionistSettingsTests: XCTestCase {
    private func settings(_ version: Int64, receptionist: Receptionist? = Receptionist(enabled: true, answerAfterS: 15, duringQuietHours: true)) -> String {
        let s = SettingsResponse(version: version, quietHours: QuietHours(mode: "off"), transcripts: Transcripts(enabled: false), receptionist: receptionist)
        return String(decoding: try! LinkJSON.encode(s), as: UTF8.self)
    }

    private func patches(_ r: ModelRig) throws -> [SettingsPatchRequest] {
        try r.transport.requests.filter { $0.method == "PATCH" && $0.url.path == "/v1/settings" }
            .map { try LinkJSON.decode(SettingsPatchRequest.self, from: $0.body ?? Data()) }
    }

    private func loaded(_ fixture: String = "settings_response_default.json") async -> ModelRig {
        let r = ModelRig(enrolled: true)
        r.transport.answer("GET /v1/settings", fixture: fixture)
        await r.model.settings.reload()
        return r
    }

    func testShownFromLinkAndHiddenWithoutTheGroup() async {
        let r = await loaded()
        XCTAssertEqual(r.model.settings.shownReceptionist, ReceptionistRules.defaultReceptionist, "off by default")
        r.transport.answer("GET /v1/settings", body: settings(5, receptionist: nil))
        await r.model.settings.reload()
        XCTAssertNil(r.model.settings.shownReceptionist, "an older Link: the section hides")
        XCTAssertNotNil(r.model.settings.transcripts, "the other groups stay")
        XCTAssertEqual(r.model.settings.change(ReceptionistChange.enabled(true)), SettingsModel.unreachable)
        await r.settle()
        XCTAssertEqual(r.paths().filter { $0.hasPrefix("PATCH") }, [])
    }

    /// Each control shows at once and sends its own field, from Link's version.
    func testEachControlSendsItsField() async throws {
        let r = await loaded()
        let gate = Gate()
        r.transport.hold("PATCH /v1/settings", until: gate)
        r.transport.answer("PATCH /v1/settings", body: settings(1, receptionist: Receptionist(enabled: true, answerAfterS: 15, duringQuietHours: true)))
        XCTAssertNil(r.model.settings.change(ReceptionistChange.enabled(true)))
        XCTAssertTrue(r.model.settings.saving)
        XCTAssertEqual(r.model.settings.pendingReceptionist, .enabled(true))
        XCTAssertEqual(r.model.settings.shownReceptionist?.enabled, true, "shown before Link answers")
        XCTAssertEqual(r.model.settings.receptionist?.enabled, false, "Link's own until then")
        XCTAssertNil(r.model.settings.changeTranscripts(true), "one change at a time, in any group")
        for _ in 0..<50 { await Task.yield() }
        gate.release()
        await r.settle()

        r.transport.answer("PATCH /v1/settings", body: settings(2, receptionist: Receptionist(enabled: true, answerAfterS: 18, duringQuietHours: true)))
        XCTAssertNil(r.model.settings.change(ReceptionistChange.answerAfter(18)))
        await r.settle()
        r.transport.answer("PATCH /v1/settings", body: settings(3, receptionist: Receptionist(enabled: true, answerAfterS: 18, duringQuietHours: false)))
        XCTAssertNil(r.model.settings.change(ReceptionistChange.duringQuietHours(false)))
        await r.settle()
        XCTAssertEqual(try patches(r), [
            SettingsPatchRequest(version: 0, receptionist: ReceptionistPatch(enabled: true)),
            SettingsPatchRequest(version: 1, receptionist: ReceptionistPatch(answerAfterS: 18)),
            SettingsPatchRequest(version: 2, receptionist: ReceptionistPatch(duringQuietHours: false)),
        ])
        XCTAssertEqual(r.model.settings.receptionist, Receptionist(enabled: true, answerAfterS: 18, duringQuietHours: false))
        // Already set: nothing to send. A delay outside 10 to 20 never leaves the phone.
        XCTAssertNil(r.model.settings.change(ReceptionistChange.answerAfter(18)))
        XCTAssertEqual(r.model.settings.change(ReceptionistChange.answerAfter(25)), "Link can't use that delay.")
        XCTAssertEqual(r.model.settings.receptionistError, "Link can't use that delay.")
        await r.settle()
        XCTAssertEqual(try patches(r).count, 3)
    }

    /// Changed on another phone meanwhile: read again and send the one change once more.
    func testA409ReadsAgainAndSendsTheChangeAgain() async throws {
        let r = await loaded()
        r.transport.answer("PATCH /v1/settings", status: 409, fixture: "error_settings_changed.json")
        r.transport.answer("GET /v1/settings", body: settings(5, receptionist: Receptionist(enabled: true, answerAfterS: 15, duringQuietHours: true)))
        r.transport.answer("PATCH /v1/settings", body: settings(6, receptionist: Receptionist(enabled: true, answerAfterS: 12, duringQuietHours: true)))
        XCTAssertNil(r.model.settings.change(ReceptionistChange.answerAfter(12)))
        await r.settle()
        XCTAssertEqual(r.paths(), ["GET /v1/settings", "PATCH /v1/settings", "GET /v1/settings", "PATCH /v1/settings"])
        XCTAssertEqual(try patches(r).map(\.version), [0, 5])
        XCTAssertEqual(try patches(r).map(\.receptionist), [ReceptionistPatch(answerAfterS: 12), ReceptionistPatch(answerAfterS: 12)])
        XCTAssertEqual(r.model.settings.receptionist?.answerAfterS, 12)
        XCTAssertEqual(r.model.settings.receptionist?.enabled, true, "the other phone's change stays")
        XCTAssertNil(r.model.settings.error)
    }

    /// Refused by Link: the error shows by the section only, and the section goes back.
    func testARefusalShowsByTheSection() async {
        let r = await loaded()
        r.transport.answer("PATCH /v1/settings", status: 422, body: #"{"error":{"code":"invalid_field","message":"x","field":"receptionist"}}"#)
        r.model.settings.change(ReceptionistChange.enabled(true))
        await r.settle()
        XCTAssertEqual(r.model.settings.receptionistError, SettingsModel.changeRefused)
        XCTAssertNil(r.model.settings.quietHoursError, "not on the Quiet hours screen")
        XCTAssertNil(r.model.settings.transcriptsError)
        XCTAssertNil(r.model.settings.batteryCareError)
        XCTAssertEqual(r.model.settings.shownReceptionist?.enabled, false)
    }

    /// A late answer to this phone's change, after another phone's newer document was read,
    /// is dropped.
    func testALateAnswerIsDropped() async throws {
        let r = await loaded()
        let gate = Gate()
        r.transport.hold("PATCH /v1/settings", until: gate)
        r.transport.answer("PATCH /v1/settings", body: settings(1, receptionist: Receptionist(enabled: true, answerAfterS: 15, duringQuietHours: true)))
        r.model.settings.change(ReceptionistChange.enabled(true))
        for _ in 0..<50 { await Task.yield() }
        r.transport.answer("GET /v1/settings", body: settings(2, receptionist: Receptionist(enabled: false, answerAfterS: 20, duringQuietHours: true)))
        await r.model.settings.reload()
        gate.release()
        await r.settle()
        XCTAssertEqual(r.model.settings.settings?.version, 2)
        XCTAssertEqual(r.model.settings.receptionist?.answerAfterS, 20)
    }

    /// The assistant's notices read the settings again, like the others.
    func testTheNoticeReadsTheSettings() async {
        let r = await loaded()
        r.transport.answer("GET /v1/settings", body: settings(5))
        let shown = await r.model.alertArrived(.server(change: .receptionistOn))
        XCTAssertEqual(shown, .show)
        await r.settle()
        XCTAssertEqual(r.model.settings.receptionist?.enabled, true)

        r.transport.answer("GET /v1/settings", body: settings(6, receptionist: ReceptionistRules.defaultReceptionist))
        await r.model.alertOpened(.server(change: .receptionistOff))
        await r.settle()
        XCTAssertEqual(r.model.settings.receptionist?.enabled, false)
    }
}

@MainActor
final class ReceptionistModelTests: XCTestCase {
    static let callId = "7c8d9e0f-1a2b-4c3d-8e4f-5a6b7c8d9e0f"

    /// `assistant.message`: Recents comes again on screen; a tap opens the call's detail.
    func testTheMessageAlertOpensTheCall() async {
        let r = ModelRig(enrolled: true)
        r.transport.answer("GET /v1/history", fixture: "history_response_assistant.json")
        let shown = await r.model.alertArrived(.assistantMessage(callId: Self.callId))
        XCTAssertEqual(shown, .show)
        await r.settle()
        XCTAssertEqual(r.model.recents.entries.first?.assistant?.outcomeValue, .message)

        r.transport.answer("GET /v1/history", fixture: "history_response_assistant.json")
        await r.model.alertOpened(.assistantMessage(callId: Self.callId))
        XCTAssertEqual(r.model.route, .call(callId: Self.callId))
        r.model.routeHandled()
        XCTAssertNil(r.model.route)
        let logs = r.logs.all.joined(separator: "\n")
        XCTAssertFalse(logs.contains("Jan de Vries"), "never the caller's name")
        XCTAssertFalse(logs.contains("offerte"), "never the reason")
        XCTAssertFalse(logs.contains("0612345678"), "never the call-back number")
        // The recents cache holds what Recents shows: the message, for the row offline.
        XCTAssertEqual(r.cache.load()?.entries.first?.assistant?.message?.urgent, true)
    }

    /// A call the assistant has shows where calls are shown, from the stream; a put-through
    /// (the phones ring) and the end take it away, and the end reads Recents again.
    func testTheAssistantsCallShows() async throws {
        let r = ModelRig(enrolled: true)
        let view = try LinkJSON.decode(CallView.self, from: try Repo.fixture("call_inbound_assistant.json"))
        func at(_ version: Int64, _ state: String = "assistant", device: String = "assistant") -> CallView {
            var v = view
            v.version = version
            v.state = state
            v.device = device
            return v
        }
        r.model.callsSeen([view], all: true)
        XCTAssertEqual(r.model.assistantCall?.callId, Self.callId)
        XCTAssertEqual(r.model.assistantCall?.text, "The assistant is answering · 06 1234 5678")
        // A reconnect's hello with the same view keeps it.
        r.model.callsSeen([view], all: true)
        XCTAssertNotNil(r.model.assistantCall)

        r.model.callsSeen([at(4, "screening", device: "ringing")], all: false)
        XCTAssertNil(r.model.assistantCall, "the phones ring now")
        r.model.callsSeen([at(5)], all: false)
        XCTAssertNotNil(r.model.assistantCall, "back to the assistant")

        r.transport.answer("GET /v1/history", fixture: "history_response_assistant.json")
        var ended = at(6, "ended")
        ended.endReason = "assistant"
        r.model.callsSeen([ended], all: false)
        XCTAssertNil(r.model.assistantCall)
        await r.settle()
        XCTAssertEqual(r.paths(), ["GET /v1/history"])

        // Missing from hello: over.
        r.model.callsSeen([at(7)], all: false)
        r.transport.answer("GET /v1/history", fixture: "history_response_assistant.json")
        r.model.callsSeen([], all: true)
        XCTAssertNil(r.model.assistantCall)
        await r.settle()
        XCTAssertEqual(r.paths().count, 2)

        // No news for 6 minutes: it hides on its own.
        r.model.callsSeen([at(8)], all: false)
        r.clock.now = r.clock.now.addingTimeInterval(LinkModel.assistantCallShown)
        XCTAssertNil(r.model.assistantCall)

        // Sign-out forgets it.
        r.model.callsSeen([at(9)], all: false)
        r.model.signOutHere()
        XCTAssertNil(r.model.assistantCall)
    }

    /// Versions only move forward: a first-ring poll still in flight when the put-through
    /// starts returns the older `assistant` view, which never brings the bar back during the
    /// screened ring, from a poll or a hello.
    func testAnOlderViewDoesntBringTheAssistantsCallBack() async throws {
        let r = ModelRig(enrolled: true)
        let view = try LinkJSON.decode(CallView.self, from: try Repo.fixture("call_inbound_assistant.json"))
        var screening = view
        screening.version = view.version + 1
        screening.state = "screening"
        screening.device = "ringing"
        r.model.callsSeen([view], all: false)
        XCTAssertNotNil(r.model.assistantCall)
        r.model.callsSeen([screening], all: false)
        XCTAssertNil(r.model.assistantCall)
        r.model.callsSeen([view], all: false)
        XCTAssertNil(r.model.assistantCall, "an older view from a poll")
        r.model.callsSeen([view], all: true)
        XCTAssertNil(r.model.assistantCall, "an older view in a hello")
        // An older view while it shows doesn't change what it shows.
        var back = view
        back.version = view.version + 2
        r.model.callsSeen([back], all: false)
        XCTAssertNotNil(r.model.assistantCall)
        r.model.callsSeen([screening], all: false)
        XCTAssertNotNil(r.model.assistantCall, "the put-through before the bar came back")
        r.model.callsSeen([screening], all: true)
        XCTAssertNotNil(r.model.assistantCall, "an older hello")
    }
}

/// The calls (contract 4.16 on iOS): the ring the assistant takes ends quietly, a screened ring
/// is a new CallKit call that answers like any call, and CallKit hears of every VoIP push.
@MainActor
final class ReceptionistCallTests: XCTestCase {
    private static func screenedPush(_ r: EngineRig, expiresIn: TimeInterval = 20) {
        r.engine.receivePush(.ok(VoIPPush(callId: Views.id, expiresAt: r.clock.now.addingTimeInterval(expiresIn), sentAt: r.clock.now, screened: true))) {
            r.completions += 1
        }
    }

    private static func screening(_ version: Int64, name: String? = "Jan de Vries", reason: String? = "Offerte") -> CallView {
        var v = Views.inbound(version, state: "screening")
        v.assistant = CallAssistant(answeredAt: Views.created, screening: AssistantScreening(callerName: name, reason: reason))
        return v
    }

    private static func assistant(_ version: Int64) -> CallView {
        var v = Views.inbound(version, state: "assistant", device: "assistant")
        v.ringExpiresAt = nil
        v.assistant = CallAssistant(answeredAt: Views.created)
        return v
    }

    /// Back with the assistant after the put-through: the view keeps the screening (contract 4.16).
    private static func back(_ version: Int64) -> CallView {
        var v = assistant(version)
        v.assistant = CallAssistant(answeredAt: Views.created, screening: AssistantScreening(callerName: "Jan de Vries", reason: "Offerte"))
        return v
    }

    func testTheAssistantAnsweringEndsTheRingAsAnsweredElsewhere() async {
        let r = EngineRig()
        await r.ringing()
        await r.emit(Self.assistant(2))
        XCTAssertEqual(r.engine.call?.phase, .ended)
        XCTAssertEqual(r.engine.call?.end, CallRules.assistantAnswered)
        XCTAssertEqual(r.system.ended.map(\.reason), [.answeredElsewhere], "not a missed-call alarm")
        XCTAssertTrue(r.notices.missed.isEmpty)
        XCTAssertEqual(r.listener.seen.last?.views.map(\.state), ["assistant"], "the model hears of the call")
    }

    func testAScreenedRingIsANewCallKitCallThatAnswers() async {
        let r = EngineRig()
        await r.ringing()
        await r.emit(Self.assistant(2))
        await r.advance(CallEngine.endShown)
        XCTAssertNil(r.engine.call)

        Self.screenedPush(r)
        let screenedUUID = ScreenedRing.uuid(r.uuid)
        XCTAssertEqual(r.system.reported.map(\.id), [r.uuid, screenedUUID], "reported before the handler returns, as a new call")
        XCTAssertEqual(r.completions, 2)
        XCTAssertEqual(r.engine.call?.phase, .ringing)
        XCTAssertEqual(r.engine.call?.screened, true)
        XCTAssertNil(r.engine.call?.screenedName, "never from the push")
        await r.settle()
        await r.emit(Self.screening(3))
        XCTAssertEqual(r.engine.call?.screenedName, "Jan de Vries")
        XCTAssertEqual(r.engine.call?.screenedReason, "Offerte")
        XCTAssertEqual(r.engine.call?.phase, .ringing)

        // Answering from CallKit (its UUID) answers the call by its id.
        r.backend.onAnswer = { id in Views.answer(id) }
        r.engine.answer()
        await r.settle()
        XCTAssertEqual(r.system.answerResults, [true])
        XCTAssertEqual(r.sip.joins.map(\.callId), [Views.id])
        r.sip.state(.connected, codec: "opus")
        await r.settle()
        XCTAssertEqual(r.engine.call?.phase, .connected)
        // Hanging up ends the screened ring's CallKit call.
        await r.emit(Views.inbound(6, state: "ended", device: "answered", reason: "completed"))
        XCTAssertEqual(r.system.ended.last?.id, screenedUUID)
    }

    /// A view of the first ring that arrives late (a poll still in flight when the screened ring
    /// started: older, `device: assistant`) doesn't end the screened ring.
    func testALateViewOfTheFirstRingDoesntEndTheScreenedRing() async {
        let r = EngineRig()
        await r.ringing()
        await r.emit(Self.assistant(2))
        XCTAssertEqual(r.engine.call?.phase, .ended)
        Self.screenedPush(r)
        await r.settle()
        XCTAssertEqual(r.engine.call?.phase, .ringing)
        await r.emit(Self.assistant(2))
        XCTAssertEqual(r.engine.call?.phase, .ringing, "an older view than the last one seen")
        XCTAssertTrue(r.system.ended.filter { $0.id == ScreenedRing.uuid(r.uuid) }.isEmpty)
        await r.emit(Self.assistant(3))
        XCTAssertEqual(r.engine.call?.phase, .ringing, "nor a newer one from before the put-through")
        await r.emit(Self.screening(4))
        XCTAssertEqual(r.engine.call?.screenedName, "Jan de Vries", "newer views still apply")
        await r.emit(Self.back(5))
        XCTAssertEqual(r.engine.call?.end, CallRules.assistantBack)
    }

    func testAScreenedRingNobodyTakesGoesBackQuietly() async {
        let r = EngineRig()
        Self.screenedPush(r)
        await r.settle()
        await r.emit(Self.screening(3))
        await r.emit(Self.back(4))
        XCTAssertEqual(r.engine.call?.end, CallRules.assistantBack)
        XCTAssertEqual(r.system.ended.map(\.id), [ScreenedRing.uuid(r.uuid)])
        XCTAssertEqual(r.system.ended.map(\.reason), [.answeredElsewhere])
        XCTAssertTrue(r.notices.missed.isEmpty)

        // The screened ring's own deadline: back to the assistant too, never a missed call.
        let late = EngineRig()
        Self.screenedPush(late, expiresIn: 20)
        await late.advance(20)
        XCTAssertEqual(late.engine.call?.end, CallRules.assistantBack)
        XCTAssertEqual(late.system.ended.map(\.reason), [.answeredElsewhere])
        XCTAssertTrue(late.notices.missed.isEmpty)
    }

    /// Declining a screened ring declines the call by its id; a repeat of the screened push is
    /// reported again and ended, as any repeat.
    func testDecliningAndRepeats() async {
        let r = EngineRig()
        Self.screenedPush(r)
        await r.settle()
        r.engine.end()
        await r.settle()
        XCTAssertEqual(r.backend.log.filter { $0 == "decline" }.count, 1)
        await r.advance(CallEngine.endShown)
        Self.screenedPush(r)
        await r.settle()
        XCTAssertEqual(r.system.reported.count, 2, "CallKit hears of every VoIP push")
        XCTAssertEqual(r.system.ended.last?.reason, .remoteEnded)
        XCTAssertEqual(r.system.ended.last?.id, ScreenedRing.uuid(r.uuid))
    }

    /// The first ring still showing (this phone missed that the assistant took it): that ring
    /// ends quietly and the put-through rings as its own CallKit call, to the screened deadline.
    /// CallKit's late End or Answer for the first ring changes nothing about it.
    func testAScreenedPushForTheRingStillShowing() async {
        let r = EngineRig()
        await r.ringing()
        Self.screenedPush(r, expiresIn: 20)
        await r.settle()
        let screenedUUID = ScreenedRing.uuid(r.uuid)
        XCTAssertEqual(r.system.reported.map(\.id), [r.uuid, screenedUUID])
        XCTAssertEqual(r.system.ended.map(\.id), [r.uuid])
        XCTAssertEqual(r.system.ended.map(\.reason), [.answeredElsewhere], "never a missed call")
        XCTAssertEqual(r.engine.call?.phase, .ringing)
        XCTAssertEqual(r.engine.call?.screened, true)
        XCTAssertTrue(r.notices.missed.isEmpty)

        r.system.endAction(r.uuid)
        let answered = await r.engine.performAnswer(r.uuid)
        await r.settle()
        XCTAssertFalse(answered)
        XCTAssertEqual(r.engine.call?.phase, .ringing)
        XCTAssertEqual(r.backend.count("decline") + r.backend.count("answer"), 0)

        await r.advance(20)
        XCTAssertEqual(r.engine.call?.end, CallRules.assistantBack)
        XCTAssertEqual(r.system.ended.map(\.id), [r.uuid, screenedUUID])
    }

    /// While Link is open the stream's screening view rings before the push; the push is then
    /// a repeat for the call on screen.
    func testTheStreamRingsAScreenedCall() async {
        let r = EngineRig()
        r.engine.setForeground(true)
        await r.settle()
        await r.emit(Self.assistant(2))
        XCTAssertNil(r.engine.call, "this phone never rang: nothing to ring")
        await r.emit(Self.screening(3))
        XCTAssertEqual(r.engine.call?.phase, .ringing)
        XCTAssertEqual(r.engine.call?.screened, true)
        XCTAssertEqual(r.engine.call?.screenedName, "Jan de Vries")
        XCTAssertEqual(r.system.reported.map(\.id), [ScreenedRing.uuid(r.uuid)])
        Self.screenedPush(r)
        await r.settle()
        XCTAssertEqual(r.system.reported.map(\.id), [ScreenedRing.uuid(r.uuid), ScreenedRing.uuid(r.uuid)])
        XCTAssertTrue(r.system.ended.isEmpty)
    }

    /// The first ring ended here a moment ago and its call still shows: the stream's screening
    /// view rings anew.
    func testTheStreamRingsAScreenedCallRightAfterTheFirstRing() async {
        let r = EngineRig()
        r.engine.setForeground(true)
        await r.ringing()
        await r.emit(Self.assistant(2))
        XCTAssertEqual(r.engine.call?.phase, .ended)
        await r.emit(Self.screening(3))
        XCTAssertEqual(r.engine.call?.phase, .ringing)
        XCTAssertEqual(r.system.reported.map(\.id), [r.uuid, ScreenedRing.uuid(r.uuid)])
    }
}
