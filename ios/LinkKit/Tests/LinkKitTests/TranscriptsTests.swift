import Foundation
import XCTest
@testable import LinkKit

/// Call transcripts (contract 4.12 and 4.14): the vectors shared with Go and Android, the
/// fixtures, the marks, the conversation's names and times, and the words.
final class TranscriptRulesTests: XCTestCase {
    private struct Vectors: Decodable {
        struct Refusal: Decodable {
            var status: Int
            var code: String
            var field: String
        }

        struct PatchCase: Decodable {
            var about: String
            var stored: Transcripts
            var patch: TranscriptsPatch?
            var want: Transcripts?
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
        let vectors = try LinkJSON.decode(Vectors.self, from: try Repo.data("server/callsvc/contract/testdata/transcripts_rules.json"))
        XCTAssertGreaterThanOrEqual(vectors.patchCases.count, 6)
        for c in vectors.patchCases {
            XCTAssertTrue((c.want == nil) != (c.error == nil), "\(c.about): exactly one of want and error")
            switch TranscriptRules.merge(c.stored, c.patch) {
            case .success(let merged):
                XCTAssertEqual(merged, c.want, c.about)
                XCTAssertNil(c.error, "\(c.about): should be refused on \(c.error?.field ?? "")")
                XCTAssertEqual(TranscriptRules.notice(c.stored, merged)?.rawValue, c.notice, c.about)
            case .failure(let refusal):
                XCTAssertEqual(c.error?.status, 422, c.about)
                XCTAssertEqual(c.error?.code, "invalid_field", c.about)
                XCTAssertEqual(refusal.field, c.error?.field, c.about)
                XCTAssertNil(c.notice, c.about)
            }
        }
    }

    func testTheSettingsFixtures() throws {
        let s = try LinkJSON.decode(SettingsResponse.self, from: try Repo.fixture("settings_response.json"))
        XCTAssertEqual(s.transcripts, Transcripts(enabled: true))
        let fresh = try LinkJSON.decode(SettingsResponse.self, from: try Repo.fixture("settings_response_default.json"))
        XCTAssertEqual(fresh.transcripts, TranscriptRules.defaultTranscripts, "a new server: off")
        let patch = try LinkJSON.decode(SettingsPatchRequest.self, from: try Repo.fixture("settings_patch_transcripts_request.json"))
        XCTAssertEqual(patch, SettingsPatchRequest(version: 4, transcripts: TranscriptsPatch(enabled: true)))
        // A server from before transcripts: the group is absent, and the switch hides.
        let older = try LinkJSON.decode(SettingsResponse.self, from: Data("""
            {"version":3,"time_zone":"Europe/Amsterdam","quiet_hours":{"mode":"off","from":"22:00","until":"07:00","active":false},
             "battery_care":{"enabled":true,"limit_percent":80}}
            """.utf8))
        XCTAssertNil(older.transcripts)
        XCTAssertFalse(String(decoding: try LinkJSON.encode(older), as: UTF8.self).contains("transcripts"))
    }

    /// The switch sends `transcripts.enabled` alone.
    func testAChangeIsOneField() throws {
        XCTAssertEqual(
            String(decoding: try LinkJSON.encode(SettingsChange.transcripts(false).request(version: 4)), as: UTF8.self),
            #"{"transcripts":{"enabled":false},"version":4}"#
        )
        let on = SettingsResponse(version: 1, quietHours: QuietHours(mode: "off"), transcripts: Transcripts(enabled: true))
        XCTAssertTrue(SettingsChange.transcripts(true).unchanged(on: on))
        XCTAssertFalse(SettingsChange.transcripts(false).unchanged(on: on))
        let older = SettingsResponse(version: 1, quietHours: QuietHours(mode: "off"))
        if case .success = SettingsChange.transcripts(true).merged(into: older) { XCTFail("an older Link has no switch") }
    }

    func testTheTranscriptFixtures() throws {
        let ready = try LinkJSON.decode(TranscriptResponse.self, from: try Repo.fixture("transcript_response_ready.json"))
        XCTAssertEqual(ready.callId, "5a6b7c8d-9e0f-4a1b-8c2d-3e4f5a6b7c8d")
        XCTAssertEqual(ready.stateValue, .ready)
        XCTAssertEqual(ready.language, "nl")
        XCTAssertTrue(ready.summary?.hasPrefix("Alex belde de tandartspraktijk") == true)
        XCTAssertEqual(ready.segments.map(\.speakerValue), [.remote, .owner, .remote, .owner])
        XCTAssertEqual(ready.segments.first, TranscriptSegment(speaker: "remote", startMs: 600, endMs: 2100, text: "Tandartspraktijk De Linde, goedemiddag."))
        XCTAssertFalse(String(describing: ready).contains("Tandarts"), "never the text in a description")

        let pending = try LinkJSON.decode(TranscriptResponse.self, from: try Repo.fixture("transcript_response_pending.json"))
        XCTAssertEqual(pending.stateValue, .pending)
        XCTAssertNil(pending.summary)
        XCTAssertNil(pending.language)
        XCTAssertEqual(pending.segments, [])

        let event = try LinkJSON.decode(TranscriptEvent.self, from: try Repo.fixture("transcript_event.json"))
        XCTAssertEqual(event, TranscriptEvent(callId: "5a6b7c8d-9e0f-4a1b-8c2d-3e4f5a6b7c8d", state: "ready"))
        let data = String(decoding: try Repo.fixture("transcript_event.json"), as: UTF8.self)
        XCTAssertEqual(LinkEvent.decode(SSEEvent(id: "9", event: "transcript", data: data)), .transcript(event))

        let missing = APIError.from(status: 404, headers: [:], body: try Repo.fixture("error_transcript_not_found.json"))
        XCTAssertEqual(missing.httpStatus, 404)
        XCTAssertEqual(missing.code, "not_found")
    }

    func testStatesAndSpeakersANewerServerAdds() throws {
        let e = HistoryEntry(callId: "c", direction: "inbound", outcome: "answered", startedAt: "2026-12-10T18:30:00Z", endedAt: "2026-12-10T18:33:00Z", transcript: "archived")
        XCTAssertEqual(e.transcriptValue, .unknown)
        XCTAssertNil(TranscriptRules.mark(e), "an unknown state shows no mark")
        XCTAssertTrue(TranscriptRules.has(e))
        XCTAssertEqual(TranscriptRules.who(.unknown), .remote, "never shown as the owner")
        XCTAssertEqual(TranscriptModel.phase(of: .unknown), .failed)
    }

    func testMarks() {
        func entry(_ t: String?) -> HistoryEntry {
            HistoryEntry(callId: "c-\(t ?? "none")", direction: "inbound", outcome: "answered", startedAt: "2026-12-10T18:30:00Z", endedAt: "2026-12-10T18:33:00Z", transcript: t)
        }
        XCTAssertEqual(TranscriptRules.mark(entry("ready")), .ready)
        XCTAssertEqual(TranscriptRules.mark(entry("pending")), .pending)
        XCTAssertNil(TranscriptRules.mark(entry("failed")), "failed shows only in the detail")
        XCTAssertNil(TranscriptRules.mark(entry(nil)))
        XCTAssertFalse(TranscriptRules.has(entry(nil)))
        XCTAssertTrue(TranscriptRules.has(entry("failed")))
        XCTAssertEqual(TranscriptRules.mark([entry("pending"), entry("ready")]), .ready)
        XCTAssertEqual(TranscriptRules.mark([entry(nil), entry("pending"), entry("failed")]), .pending)
        XCTAssertNil(TranscriptRules.mark([entry(nil), entry("failed")]))
        XCTAssertEqual(TranscriptRules.markText(.ready), "Transcript")
        XCTAssertEqual(TranscriptRules.markText(.pending), "Transcribing…")
    }

    /// Recents rows carry the mark, and an opened folded row each call's own state.
    func testRecentsRows() {
        let cal = RecentsCalendar(timeZone: TimeZone(identifier: "Europe/Amsterdam")!, today: date("2026-12-10T12:00:00Z"))
        func entry(_ id: String, _ t: String?, start: String) -> HistoryEntry {
            HistoryEntry(
                callId: id, direction: "inbound", outcome: "answered", remote: RemoteParty(number: "+31612345678", presentation: "allowed"),
                startedAt: start, answeredAt: start, endedAt: "2026-12-10T18:40:00Z", transcript: t
            )
        }
        let one = RecentsRules.row(entry("a", "ready", start: "2026-12-10T18:30:00Z"), selfDeviceId: nil, seenUpTo: nil, calendar: cal)
        XCTAssertEqual(one.transcript, .ready)
        XCTAssertEqual(one.calls.map(\.transcript), [.ready])
        let none = RecentsRules.row(entry("b", nil, start: "2026-12-10T18:30:00Z"), selfDeviceId: nil, seenUpTo: nil, calendar: cal)
        XCTAssertNil(none.transcript)
        let folded = RecentsRules.row(
            [entry("c", "failed", start: "2026-12-10T18:35:00Z"), entry("d", "pending", start: "2026-12-10T18:30:00Z"), entry("e", nil, start: "2026-12-10T18:20:00Z")],
            selfDeviceId: nil, seenUpTo: nil, calendar: cal
        )
        XCTAssertEqual(folded.transcript, .pending)
        XCTAssertEqual(folded.calls.map(\.transcript), [.failed, .pending, nil])
    }

    /// The owner appears as "You" and the other party by contact name or number.
    func testTurns() throws {
        let ready = try LinkJSON.decode(TranscriptResponse.self, from: try Repo.fixture("transcript_response_ready.json"))
        let turns = TranscriptRules.turns(ready, remoteName: "Tandarts De Linde")
        XCTAssertEqual(turns.map(\.who), [.remote, .owner, .remote, .owner])
        XCTAssertEqual(turns.map(\.name), ["Tandarts De Linde", "You", "Tandarts De Linde", "You"])
        XCTAssertEqual(turns.map(\.time), ["0:00", "0:02", "0:07", "0:12"])
        XCTAssertEqual(turns.map(\.id), [0, 1, 2, 3])
        XCTAssertEqual(turns.map(\.text), ready.segments.map(\.text))
        XCTAssertFalse(String(describing: turns[0]).contains("goedemiddag"), "never the text in a description")

        let assistant = TranscriptResponse(callId: "x", state: "ready", segments: [TranscriptSegment(speaker: "assistant", startMs: 0, endMs: 900, text: "Hallo")])
        XCTAssertEqual(TranscriptRules.turns(assistant, remoteName: "x").map(\.name), ["Assistant"])

        let names = ContactNames([ContactCard(id: "a", name: "Anna de Vries", phones: [ContactPhone("06 1234 5678")])])
        func entry(_ number: String?, _ presentation: String = "allowed") -> HistoryEntry {
            HistoryEntry(callId: "c", direction: "inbound", outcome: "answered", remote: RemoteParty(number: number, presentation: presentation), startedAt: "2026-12-10T18:30:00Z", endedAt: "2026-12-10T18:33:00Z")
        }
        XCTAssertEqual(TranscriptRules.remoteName(entry("+31612345678"), names: names), "Anna de Vries")
        XCTAssertEqual(TranscriptRules.remoteName(entry("+31201234567"), names: names), "020 123 4567")
        XCTAssertEqual(TranscriptRules.remoteName(entry(nil, "restricted"), names: names), "Other person")
    }

    func testTimes() {
        XCTAssertEqual(TranscriptRules.time(0), "0:00")
        XCTAssertEqual(TranscriptRules.time(-5), "0:00")
        XCTAssertEqual(TranscriptRules.time(2400), "0:02")
        XCTAssertEqual(TranscriptRules.time(760_000), "12:40")
        XCTAssertEqual(TranscriptRules.time(3_849_000), "1:04:09")
        XCTAssertEqual(TranscriptRules.time(7_200_000), "2:00:00")
    }

    func testWords() {
        XCTAssertEqual(TranscriptRules.switchLine(Transcripts(enabled: true)), "Calls are recorded, transcribed and summarised at home")
        XCTAssertEqual(TranscriptRules.switchLine(Transcripts(enabled: false)), "Off: calls aren't recorded")
        XCTAssertTrue(TranscriptRules.how.contains("on its own computer at home"))
        XCTAssertTrue(TranscriptRules.how.contains("The audio is deleted afterwards."))
        XCTAssertTrue(TranscriptRules.how.contains("Nobody on the call hears an announcement."))
        XCTAssertEqual(TranscriptRules.shareText(title: "Anna de Vries", when: "Today, 19:30", summary: "S."), "Anna de Vries · Today, 19:30\n\nS.")
        XCTAssertEqual(TranscriptRules.shareText(title: "Anna de Vries", when: nil, summary: "S."), "Anna de Vries\n\nS.")
        XCTAssertEqual(ServerChange.transcriptsOn.alertText?.title, "Transcripts on")
        XCTAssertFalse(ServerChange.transcriptsOff.aboutPhones)
    }
}

@MainActor
final class TranscriptsSettingsTests: XCTestCase {
    private func settings(_ version: Int64, transcripts: Transcripts? = Transcripts(enabled: true)) -> String {
        let s = SettingsResponse(version: version, quietHours: QuietHours(mode: "off"), batteryCare: BatteryCare(enabled: true, limitPercent: 85), transcripts: transcripts)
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
        XCTAssertEqual(r.model.settings.transcripts, Transcripts(enabled: false), "off by default")
        XCTAssertEqual(r.model.settings.shownTranscripts, Transcripts(enabled: false))
        r.transport.answer("GET /v1/settings", body: settings(5, transcripts: nil))
        await r.model.settings.reload()
        XCTAssertNil(r.model.settings.shownTranscripts, "an older Link: the switch hides")
        XCTAssertNotNil(r.model.settings.batteryCare, "the other groups stay")
        XCTAssertEqual(r.model.settings.changeTranscripts(true), SettingsModel.unreachable)
        await r.settle()
        XCTAssertEqual(r.paths().filter { $0.hasPrefix("PATCH") }, [])
    }

    /// Turning it on shows at once and sends only `enabled`, from Link's version.
    func testTurningOnSendsEnabledAlone() async throws {
        let r = await loaded()
        let gate = Gate()
        r.transport.hold("PATCH /v1/settings", until: gate)
        r.transport.answer("PATCH /v1/settings", body: settings(1))
        XCTAssertNil(r.model.settings.changeTranscripts(true))
        XCTAssertTrue(r.model.settings.saving)
        XCTAssertEqual(r.model.settings.pendingTranscripts, true)
        XCTAssertNil(r.model.settings.pendingBatteryCare)
        XCTAssertEqual(r.model.settings.shownTranscripts, Transcripts(enabled: true), "shown before Link answers")
        XCTAssertEqual(r.model.settings.transcripts?.enabled, false, "Link's own until then")
        XCTAssertNil(r.model.settings.change(BatteryCareChange.enabled(false)), "one change at a time, in any group")
        for _ in 0..<50 { await Task.yield() }
        gate.release()
        await r.settle()
        XCTAssertEqual(try patches(r), [SettingsPatchRequest(version: 0, transcripts: TranscriptsPatch(enabled: true))])
        XCTAssertFalse(r.model.settings.saving)
        XCTAssertNil(r.model.settings.pendingTranscripts)
        XCTAssertEqual(r.model.settings.transcripts, Transcripts(enabled: true))
        // Already on: nothing to send.
        XCTAssertNil(r.model.settings.changeTranscripts(true))
        await r.settle()
        XCTAssertEqual(try patches(r).count, 1)
    }

    /// Changed on another phone meanwhile: read again and send the one change once more.
    func testA409ReadsAgainAndSendsTheChangeAgain() async throws {
        let r = await loaded()
        r.transport.answer("PATCH /v1/settings", status: 409, fixture: "error_settings_changed.json")
        r.transport.answer("GET /v1/settings", body: settings(5, transcripts: Transcripts(enabled: false)))
        r.transport.answer("PATCH /v1/settings", body: settings(6))
        XCTAssertNil(r.model.settings.changeTranscripts(true))
        await r.settle()
        XCTAssertEqual(r.paths(), ["GET /v1/settings", "PATCH /v1/settings", "GET /v1/settings", "PATCH /v1/settings"])
        XCTAssertEqual(try patches(r).map(\.version), [0, 5])
        XCTAssertEqual(try patches(r).map(\.transcripts), [TranscriptsPatch(enabled: true), TranscriptsPatch(enabled: true)])
        XCTAssertEqual(r.model.settings.transcripts, Transcripts(enabled: true))
        XCTAssertNil(r.model.settings.error)

        // The other phone turned it off meanwhile, and this one asks for off too: nothing more to send.
        r.transport.answer("PATCH /v1/settings", status: 409, fixture: "error_settings_changed.json")
        r.transport.answer("GET /v1/settings", body: settings(7, transcripts: Transcripts(enabled: false)))
        XCTAssertNil(r.model.settings.changeTranscripts(false))
        await r.settle()
        XCTAssertEqual(try patches(r).count, 3)
        XCTAssertEqual(r.model.settings.transcripts, Transcripts(enabled: false))
        XCTAssertNil(r.model.settings.error)
    }

    /// Refused by Link: the error shows by the switch only, and the switch goes back.
    func testARefusalShowsByTheSwitch() async {
        let r = await loaded()
        r.transport.answer("PATCH /v1/settings", status: 422, body: #"{"error":{"code":"invalid_field","message":"x","field":"transcripts"}}"#)
        r.model.settings.changeTranscripts(true)
        await r.settle()
        XCTAssertEqual(r.model.settings.transcriptsError, SettingsModel.changeRefused)
        XCTAssertNil(r.model.settings.quietHoursError, "not on the Quiet hours screen")
        XCTAssertNil(r.model.settings.batteryCareError)
        XCTAssertEqual(r.model.settings.shownTranscripts, Transcripts(enabled: false))
    }

    /// A transcripts notice reads the settings again, like the others.
    func testTheNoticeReadsTheSettings() async {
        let r = await loaded()
        r.transport.answer("GET /v1/settings", body: settings(5))
        let shown = await r.model.alertArrived(.server(change: .transcriptsOn))
        XCTAssertEqual(shown, .show)
        await r.settle()
        XCTAssertEqual(r.model.settings.transcripts, Transcripts(enabled: true))
        XCTAssertEqual(r.paths(), ["GET /v1/settings", "GET /v1/settings"])

        r.transport.answer("GET /v1/settings", body: settings(6, transcripts: Transcripts(enabled: false)))
        await r.model.alertOpened(.server(change: .transcriptsOff))
        await r.settle()
        XCTAssertEqual(r.model.settings.transcripts, Transcripts(enabled: false))
    }
}

@MainActor
final class TranscriptModelTests: XCTestCase {
    static let callId = "5a6b7c8d-9e0f-4a1b-8c2d-3e4f5a6b7c8d"
    static let path = "GET /v1/calls/\(callId)/transcript"

    func testReadyKeepsTheTextInMemoryAndLogsNone() async {
        let r = ModelRig(enrolled: true)
        let t = r.model.transcript
        r.transport.answer(Self.path, fixture: "transcript_response_ready.json")
        t.open(Self.callId)
        XCTAssertEqual(t.phase, .loading)
        XCTAssertEqual(t.callId, Self.callId)
        await r.settle()
        XCTAssertEqual(t.phase, .ready)
        XCTAssertEqual(t.transcript?.segments.count, 4)
        XCTAssertFalse(t.refreshing)
        XCTAssertEqual(r.paths(), [Self.path.replacingOccurrences(of: "GET ", with: "GET ")])
        let logs = r.logs.all.joined(separator: "\n")
        XCTAssertTrue(logs.contains("transcript call=\(Self.callId) state=ready segments=4"))
        XCTAssertFalse(logs.contains("Tandarts"), "never the text")
        XCTAssertFalse(logs.contains("afspraak"), "never the summary")

        t.close()
        XCTAssertEqual(t.phase, .closed)
        XCTAssertNil(t.transcript, "gone from memory when the detail closes")
        XCTAssertNil(t.callId)
    }

    func testPendingThenTheEventReadsAgain() async {
        let r = ModelRig(enrolled: true)
        let t = r.model.transcript
        r.transport.answer(Self.path, body: #"{"call_id":"\#(Self.callId)","state":"pending","segments":[]}"#)
        t.open(Self.callId)
        await r.settle()
        XCTAssertEqual(t.phase, .pending)

        // Another call's event changes nothing here.
        r.model.transcript.changed(TranscriptEvent(callId: "7f3a1c90-4b2e-4f18-8c3d-91a0e5b62d11", state: "ready"))
        await r.settle()
        XCTAssertEqual(r.paths().count, 1)

        r.transport.answer(Self.path, fixture: "transcript_response_ready.json")
        t.changed(TranscriptEvent(callId: Self.callId, state: "ready"))
        XCTAssertTrue(t.refreshing, "the pending state stays while it reads")
        XCTAssertEqual(t.phase, .pending)
        await r.settle()
        XCTAssertEqual(t.phase, .ready)
        XCTAssertEqual(r.paths().count, 2)
    }

    func testNotFoundFailedPausedAndUnreachable() async {
        let r = ModelRig(enrolled: true)
        let t = r.model.transcript
        r.transport.answer(Self.path, status: 404, fixture: "error_transcript_not_found.json")
        t.open(Self.callId)
        await r.settle()
        XCTAssertEqual(t.phase, .notFound)

        r.transport.answer(Self.path, body: #"{"call_id":"\#(Self.callId)","state":"failed","segments":[]}"#)
        t.retry()
        await r.settle()
        XCTAssertEqual(t.phase, .failed)

        let other = "7f3a1c90-4b2e-4f18-8c3d-91a0e5b62d11"
        r.transport.answer("GET /v1/calls/\(other)/transcript", status: 403, body: #"{"error":{"code":"device_disabled","message":"x"}}"#)
        t.open(other)
        XCTAssertNil(t.transcript, "another call starts empty")
        await r.settle()
        XCTAssertEqual(t.phase, .paused)

        // No scripted answer: unreachable; Try again reads once more.
        t.retry()
        await r.settle()
        XCTAssertEqual(t.phase, .unreachable)
        XCTAssertTrue(r.logs.all.contains("transcript call=\(other) read failed status=403 code=device_disabled"))
    }

    /// A failed reload keeps what shows.
    func testAFailedReloadKeepsTheTranscript() async {
        let r = ModelRig(enrolled: true)
        let t = r.model.transcript
        r.transport.answer(Self.path, fixture: "transcript_response_ready.json")
        t.open(Self.callId)
        await r.settle()
        t.retry()
        await r.settle()
        XCTAssertEqual(t.phase, .ready)
        XCTAssertNotNil(t.transcript)
        XCTAssertFalse(t.refreshing)
    }

    /// A reconnect reads an open transcript that isn't settled; a settled one stays.
    func testTheStreamReconnectingReadsAPendingOne() async {
        let r = ModelRig(enrolled: true)
        let t = r.model.transcript
        r.transport.answer(Self.path, body: #"{"call_id":"\#(Self.callId)","state":"pending","segments":[]}"#)
        t.open(Self.callId)
        await r.settle()
        r.transport.answer(Self.path, fixture: "transcript_response_ready.json")
        t.streamConnected()
        await r.settle()
        XCTAssertEqual(t.phase, .ready)
        t.streamConnected()
        await r.settle()
        XCTAssertEqual(r.paths().filter { $0.hasSuffix("/transcript") }.count, 2, "ready: not read again")
    }

    /// A late answer for a detail that closed or moved on is dropped.
    func testALateAnswerIsDropped() async {
        let r = ModelRig(enrolled: true)
        let t = r.model.transcript
        let gate = Gate()
        r.transport.hold(Self.path, until: gate)
        r.transport.answer(Self.path, fixture: "transcript_response_ready.json")
        t.open(Self.callId)
        for _ in 0..<20 { await Task.yield() }
        t.close()
        gate.release()
        await r.settle()
        XCTAssertEqual(t.phase, .closed)
        XCTAssertNil(t.transcript)
    }

    /// Deleting the call (here, or the `deleted` event from another phone) ends its transcript.
    func testDeletingTheCallEndsIt() async {
        let entry = HistoryEntry(
            callId: Self.callId, direction: "inbound", outcome: "answered", startedAt: "2026-12-10T18:30:00Z", endedAt: "2026-12-10T18:33:00Z", transcript: "ready"
        )
        let r = ModelRig(enrolled: true, history: HistoryResponse(entries: [entry]))
        let t = r.model.transcript
        r.transport.answer(Self.path, fixture: "transcript_response_ready.json")
        t.open(Self.callId)
        await r.settle()
        r.model.deleted(DeletedEvent(kind: "history", ids: [Self.callId]))
        XCTAssertEqual(t.phase, .notFound)
        XCTAssertNil(t.transcript)

        r.transport.answer(Self.path, fixture: "transcript_response_ready.json")
        t.open(Self.callId)
        await r.settle()
        XCTAssertEqual(t.phase, .ready)
        let r2 = ModelRig(enrolled: true, history: HistoryResponse(entries: [entry]))
        r2.transport.answer(Self.path, fixture: "transcript_response_ready.json")
        r2.model.transcript.open(Self.callId)
        await r2.settle()
        r2.model.deleteCalls([Self.callId])
        XCTAssertEqual(r2.model.transcript.phase, .notFound)
    }

    /// The `transcript` event moves the Recents mark at once, saved without any text; an
    /// unknown call reads Recents again.
    func testTheEventMovesTheRecentsMark() async throws {
        let entry = HistoryEntry(
            callId: Self.callId, direction: "inbound", outcome: "answered", startedAt: "2026-12-10T18:30:00Z", endedAt: "2026-12-10T18:33:00Z", transcript: "pending"
        )
        let r = ModelRig(enrolled: true, history: HistoryResponse(entries: [entry]))
        XCTAssertEqual(r.model.recents.entries.first?.transcriptValue, .pending)
        r.model.transcriptChanged(TranscriptEvent(callId: Self.callId, state: "ready"))
        XCTAssertEqual(r.model.recents.entries.first?.transcriptValue, .ready)
        XCTAssertEqual(r.cache.load()?.entries.first?.transcript, "ready", "the cache keeps the state word")
        await r.settle()
        XCTAssertEqual(r.paths(), [], "a known call reads nothing")

        r.transport.answer("GET /v1/history", body: #"{"entries":[]}"#)
        r.model.transcriptChanged(TranscriptEvent(callId: "7f3a1c90-4b2e-4f18-8c3d-91a0e5b62d11", state: "pending"))
        await r.settle()
        XCTAssertEqual(r.paths(), ["GET /v1/history"])
    }

    func testSignOutForgetsIt() async {
        let r = ModelRig(enrolled: true)
        r.transport.answer(Self.path, fixture: "transcript_response_ready.json")
        r.model.transcript.open(Self.callId)
        await r.settle()
        r.model.signOutHere()
        XCTAssertNil(r.model.transcript.transcript)
        XCTAssertEqual(r.model.transcript.phase, .closed)
    }
}
