import Foundation
import XCTest
@testable import LinkKit

/// The settings and quiet hours (docs/server-settings.md A): the fixtures, the rule vectors
/// shared with Go and Android, the words, and the model's reads and changes.
final class SettingsRulesTests: XCTestCase {
    private struct Vectors: Decodable {
        struct Refusal: Decodable {
            var status: Int
            var code: String
            var field: String
        }

        struct PatchCase: Decodable {
            var about: String
            var stored: QuietHoursGroup
            var patch: QuietHoursPatch?
            var want: QuietHoursGroup?
            var error: Refusal?
        }

        enum CodingKeys: String, CodingKey {
            case patchCases = "patch_cases"
        }

        var patchCases: [PatchCase]
    }

    /// Every `patch_cases` vector (the merge and its checks); `notice` and `active_cases` are
    /// the server's.
    func testThePatchVectors() throws {
        let vectors = try LinkJSON.decode(Vectors.self, from: try Repo.data("server/callsvc/contract/testdata/settings_rules.json"))
        XCTAssertGreaterThan(vectors.patchCases.count, 20)
        for c in vectors.patchCases {
            XCTAssertTrue((c.want == nil) != (c.error == nil), "\(c.about): exactly one of want and error")
            switch SettingsRules.merge(c.stored, c.patch) {
            case .success(let merged):
                XCTAssertEqual(merged, c.want, c.about)
                XCTAssertNil(c.error, "\(c.about): should be refused on \(c.error?.field ?? "")")
            case .failure(let refusal):
                XCTAssertEqual(c.error?.status, 422, c.about)
                XCTAssertEqual(c.error?.code, "invalid_field", c.about)
                XCTAssertEqual(refusal.field, c.error?.field, c.about)
            }
        }
    }

    func testTimes() {
        for good in ["00:00", "07:00", "22:30", "23:59", "12:05"] { XCTAssertTrue(SettingsRules.isTime(good), good) }
        for bad in ["", "7:00", "24:00", "07:60", "22:00:00", " 22:00", "22-00", "２２:００", "ab:cd", "-1:00"] {
            XCTAssertFalse(SettingsRules.isTime(bad), bad)
        }
        XCTAssertEqual(SettingsRules.time(hour: 7, minute: 5), "07:05")
        XCTAssertEqual(SettingsRules.hourMinute("22:30")?.hour, 22)
        XCTAssertEqual(SettingsRules.hourMinute("22:30")?.minute, 30)
        XCTAssertNil(SettingsRules.hourMinute("24:00"))
    }

    func testTheFixtures() throws {
        let s = try LinkJSON.decode(SettingsResponse.self, from: try Repo.fixture("settings_response.json"))
        XCTAssertEqual(s.version, 4)
        XCTAssertEqual(s.timeZone, "Europe/Amsterdam")
        XCTAssertEqual(s.quietHours, QuietHours(mode: "scheduled", from: "22:30", until: "07:00", active: true, changesAt: "2033-05-18T05:00:00Z"))
        XCTAssertEqual(s.quietHours.modeValue, .scheduled)
        let fresh = try LinkJSON.decode(SettingsResponse.self, from: try Repo.fixture("settings_response_default.json"))
        XCTAssertEqual(fresh.version, 0)
        XCTAssertEqual(fresh.quietHours, QuietHours(mode: "off", from: "22:00", until: "07:00", active: false))
        XCTAssertNil(fresh.quietHours.changesAt)
        let event = try XCTUnwrap(String(data: try Repo.fixture("settings_event.json"), encoding: .utf8))
        XCTAssertEqual(LinkEvent.decode(SSEEvent(id: "9", event: "settings", data: event)), .settings(SettingsEvent(version: 5)))
        let changed = APIError.from(status: 409, headers: [:], body: try Repo.fixture("error_settings_changed.json"))
        XCTAssertEqual(changed.code, "settings_changed")
        // Groups a later server adds are ignored; a mode this app doesn't know is unknown.
        let later = try LinkJSON.decode(SettingsResponse.self, from: Data("""
            {"version":9,"time_zone":"Europe/Amsterdam","quiet_hours":{"mode":"weekdays","from":"22:00","until":"07:00","active":false},
             "transcripts":{"enabled":true}}
            """.utf8))
        XCTAssertEqual(later.quietHours.modeValue, .unknown)
        XCTAssertEqual(SettingsRules.summary(later.quietHours), "Unknown")
    }

    /// Each change sends only its field.
    func testAChangeIsOneField() throws {
        func json(_ change: QuietHoursChange) throws -> String {
            String(decoding: try LinkJSON.encode(SettingsPatchRequest(version: 4, quietHours: change.patch)), as: UTF8.self)
        }
        XCTAssertEqual(try json(.mode(.on)), #"{"quiet_hours":{"mode":"on"},"version":4}"#)
        XCTAssertEqual(try json(.mode(.scheduled)), #"{"quiet_hours":{"mode":"scheduled"},"version":4}"#)
        XCTAssertEqual(try json(.from("23:15")), #"{"quiet_hours":{"from":"23:15"},"version":4}"#)
        XCTAssertEqual(try json(.until("06:45")), #"{"quiet_hours":{"until":"06:45"},"version":4}"#)
    }

    /// Settings' row and the screen's status line; times in the document's zone, never the phone's.
    func testWords() throws {
        let zone = try XCTUnwrap(TimeZone(identifier: "Europe/Amsterdam"))
        let scheduled = try LinkJSON.decode(SettingsResponse.self, from: try Repo.fixture("settings_response.json"))
        XCTAssertEqual(SettingsRules.summary(scheduled.quietHours), "22:30–07:00")
        XCTAssertEqual(SettingsRules.statusLine(scheduled.quietHours, timeZone: scheduled.zone), "On until 07:00", "05:00 UTC is 07:00 in summer")
        XCTAssertEqual(SettingsRules.summary(QuietHours(mode: "off")), "Off")
        XCTAssertNil(SettingsRules.statusLine(QuietHours(mode: "off"), timeZone: zone))
        XCTAssertEqual(SettingsRules.summary(QuietHours(mode: "on", active: true)), "On")
        XCTAssertEqual(SettingsRules.statusLine(QuietHours(mode: "on", active: true), timeZone: zone), "On now")
        // Waiting for 22:30 on a winter evening (21:30 UTC).
        let waiting = QuietHours(mode: "scheduled", from: "22:30", until: "07:00", active: false, changesAt: "2026-12-14T21:30:00Z")
        XCTAssertEqual(SettingsRules.statusLine(waiting, timeZone: zone), "Starts at 22:30")
        XCTAssertEqual(SettingsRules.statusLine(waiting, timeZone: try XCTUnwrap(TimeZone(identifier: "America/New_York"))), "Starts at 16:30")
        // Without changes_at, the stored hours.
        XCTAssertEqual(SettingsRules.statusLine(QuietHours(mode: "scheduled", from: "13:00", until: "14:00", active: true), timeZone: zone), "On until 14:00")
        XCTAssertEqual(SettingsRules.statusLine(QuietHours(mode: "scheduled", from: "13:00", until: "14:00"), timeZone: zone), "Starts at 13:00")
        XCTAssertEqual(SettingsRefusal(field: "quiet_hours.until", reason: .sameTimes).message, "Start and end can't be the same.")
        XCTAssertEqual(scheduled.zone.identifier, "Europe/Amsterdam")
        XCTAssertEqual(SettingsResponse(version: 1, timeZone: "Mars/Olympus", quietHours: QuietHours(mode: "off")).zone.identifier, "Europe/Amsterdam")
    }

    /// Recents: a call quiet hours sent to voicemail.
    func testAQuietHoursCallInRecents() {
        let cal = RecentsCalendar(timeZone: TimeZone(identifier: "Europe/Amsterdam")!, today: date("2026-12-10T12:00:00Z"))
        let e = HistoryEntry(
            callId: "q1", direction: "inbound", outcome: "missed", endReason: "quiet_hours", device: nil, handledBy: nil,
            remote: RemoteParty(number: "+31201234567", presentation: "allowed"), startedAt: "2026-12-10T22:15:00Z", answeredAt: nil,
            endedAt: "2026-12-10T22:15:00Z"
        )
        XCTAssertEqual(e.endReasonValue, .quietHours)
        let row = RecentsRules.row(e, selfDeviceId: nil, seenUpTo: nil, calendar: cal)
        XCTAssertEqual(row.subtitle, "Missed · 23:15 · quiet hours")
        XCTAssertEqual(row.summary, "Missed · quiet hours")
        XCTAssertEqual(row.icon, .missed)
        XCTAssertTrue(row.missed)
        XCTAssertEqual(CallRules.missed(.quietHours).detail, "quiet hours")
    }
}

@MainActor
final class SettingsModelTests: XCTestCase {
    private func settings(
        _ version: Int64, mode: String = "scheduled", from: String = "22:30", until: String = "07:00", active: Bool = false,
        changesAt: String? = nil
    ) -> String {
        let q = QuietHours(mode: mode, from: from, until: until, active: active, changesAt: changesAt)
        return String(decoding: try! LinkJSON.encode(SettingsResponse(version: version, quietHours: q)), as: UTF8.self)
    }

    /// The PATCHes the model sent, as the server read them (a field left out reads as nil).
    private func patches(_ r: ModelRig) throws -> [SettingsPatchRequest] {
        try r.transport.requests.filter { $0.method == "PATCH" && $0.url.path == "/v1/settings" }
            .map { try LinkJSON.decode(SettingsPatchRequest.self, from: $0.body ?? Data()) }
    }

    private func patch(_ version: Int64, mode: String? = nil, from: String? = nil, until: String? = nil) -> SettingsPatchRequest {
        SettingsPatchRequest(version: version, quietHours: QuietHoursPatch(mode: mode, from: from, until: until))
    }

    private func loaded(_ fixture: String = "settings_response.json") async -> ModelRig {
        let r = ModelRig(enrolled: true)
        r.transport.answer("GET /v1/settings", fixture: fixture)
        await r.model.settings.reload()
        return r
    }

    private func advance(_ r: ModelRig, _ seconds: TimeInterval) async {
        let end = r.clock.now.addingTimeInterval(seconds)
        await r.settle()
        while r.clock.fireNext(until: end) { await r.settle() }
        r.clock.now = end
        await r.settle()
    }

    func testLoadsTheSettings() async {
        let r = ModelRig(enrolled: true)
        let s = r.model.settings
        XCTAssertFalse(s.available, "hidden until Link answers")
        XCTAssertNil(s.quietHours)
        r.transport.answer("GET /v1/settings", fixture: "settings_response.json")
        await s.reload()
        XCTAssertTrue(s.available)
        XCTAssertEqual(s.settings?.version, 4)
        XCTAssertEqual(s.quietHours?.modeValue, .scheduled)
        XCTAssertTrue(s.quietHoursActive)
        XCTAssertEqual(s.shown, QuietHoursGroup(mode: "scheduled", from: "22:30", until: "07:00"))
        XCTAssertEqual(r.paths(), ["GET /v1/settings"])
        XCTAssertTrue(r.logs.all.contains("settings loaded version=4 quiet_hours=scheduled"))
    }

    /// An older Link (404) hides quiet hours; a newer one later shows them.
    func testAnOlderLinkHidesQuietHours() async {
        let r = await loaded()
        XCTAssertTrue(r.model.settings.available)
        r.transport.answer("GET /v1/settings", status: 404, body: #"{"error":{"code":"not_found","message":"x"}}"#)
        await r.model.settings.reload()
        XCTAssertFalse(r.model.settings.available)
        XCTAssertTrue(r.model.settings.notFound)
        XCTAssertNil(r.model.settings.quietHours)
        XCTAssertFalse(r.model.settings.quietHoursActive)
        XCTAssertNil(r.model.settings.loadError)
        XCTAssertNotNil(r.model.settings.change(.mode(.on)), "nothing to change")
        XCTAssertEqual(r.paths().filter { $0.hasPrefix("PATCH") }, [])

        r.transport.answer("GET /v1/settings", fixture: "settings_response_default.json")
        r.model.settingsChanged(version: 0)
        await r.settle()
        XCTAssertTrue(r.model.settings.available)
        XCTAssertEqual(r.model.settings.quietHours?.modeValue, .off)

        // A change answered 404 hides them the same way, after a failed read in front: its
        // error goes, and nothing is read again.
        r.model.settings.setForeground(true)
        await r.model.settings.reload()
        XCTAssertEqual(r.model.settings.loadError, SettingsModel.unreachable)
        r.transport.answer("PATCH /v1/settings", status: 404, body: #"{"error":{"code":"not_found","message":"x"}}"#)
        XCTAssertNil(r.model.settings.change(.mode(.on)))
        await r.settle()
        XCTAssertTrue(r.model.settings.notFound)
        XCTAssertFalse(r.model.settings.available)
        XCTAssertNil(r.model.settings.loadError)
        XCTAssertNil(r.model.settings.error)
        let sent = r.paths().count
        await advance(r, 3_600)
        XCTAssertEqual(r.paths().count, sent, "nothing read again")
    }

    /// Other failures keep what Link said last, and say why.
    func testAFailedReadKeepsTheLastAnswer() async {
        let r = await loaded()
        await r.model.settings.reload()
        XCTAssertEqual(r.model.settings.loadError, SettingsModel.unreachable)
        XCTAssertEqual(r.model.settings.settings?.version, 4)
        XCTAssertTrue(r.model.settings.available)
        r.transport.answer("GET /v1/settings", status: 500, body: #"{"error":{"code":"internal","message":"x"}}"#)
        await r.model.settings.reload()
        XCTAssertEqual(r.model.settings.loadError, "The Link server had a problem. Try again.")
        XCTAssertTrue(r.model.settings.quietHoursActive)
        r.transport.answer("GET /v1/settings", fixture: "settings_response.json")
        await r.model.settings.reload()
        XCTAssertNil(r.model.settings.loadError)

        // A read's own words: never "the change", never a code or a field.
        r.transport.answer("GET /v1/settings", status: 403, body: #"{"error":{"code":"device_disabled","message":"x"}}"#)
        await r.model.settings.reload()
        XCTAssertEqual(r.model.settings.loadError, "This phone is paused on the server.")
        r.transport.answer("GET /v1/settings", status: 422, body: #"{"error":{"code":"invalid_field","message":"x","field":"quiet_hours.until"}}"#)
        await r.model.settings.reload()
        XCTAssertEqual(r.model.settings.loadError, "Can't read the quiet hours from Link.")
        XCTAssertTrue(r.logs.all.contains("settings read failed status=422 code=invalid_field field=quiet_hours.until"))
        r.transport.answer("GET /v1/settings", status: 403, body: #"{"error":{"code":"forbidden","message":"x"}}"#)
        await r.model.settings.reload()
        XCTAssertEqual(r.model.settings.loadError, "Can't read the quiet hours from Link.")
        XCTAssertEqual(r.model.settings.settings?.version, 4, "the last answer stays")

        r.transport.answer("GET /v1/settings", status: 401, body: #"{"error":{"code":"unauthorized","message":"x"}}"#)
        await r.model.settings.reload()
        XCTAssertFalse(r.model.enrolled, "a 401 signs out")
        XCTAssertNil(r.model.settings.settings, "and forgets the settings")
    }

    /// Turning quiet hours on from the fixture's version 4 sends exactly the contract's request;
    /// the choice shows while it's on its way, with the controls off.
    func testTurningOnSendsTheModeAlone() async throws {
        let r = await loaded()
        let gate = Gate()
        r.transport.hold("PATCH /v1/settings", until: gate)
        r.transport.answer("PATCH /v1/settings", body: settings(5, mode: "on", active: true))
        XCTAssertNil(r.model.settings.change(.mode(.on)))
        XCTAssertTrue(r.model.settings.saving)
        XCTAssertEqual(r.model.settings.shown?.mode, "on", "shown before Link answers")
        XCTAssertEqual(r.model.settings.quietHours?.mode, "scheduled", "Link's own until then")
        XCTAssertNil(r.model.settings.change(.from("23:00")), "ignored while a change is on its way")
        for _ in 0..<50 { await Task.yield() }
        gate.release()
        await r.settle()
        XCTAssertFalse(r.model.settings.saving)
        XCTAssertNil(r.model.settings.pending)
        XCTAssertEqual(r.model.settings.settings?.version, 5)
        XCTAssertEqual(r.model.settings.quietHours?.modeValue, .on)
        let sent = try XCTUnwrap(r.transport.requests.last { $0.method == "PATCH" }?.body)
        try assertSameJSON(sent, try Repo.fixture("settings_patch_request.json"), "the contract's request")
        XCTAssertEqual(r.paths(), ["GET /v1/settings", "PATCH /v1/settings"])
        // The event for this phone's own change reads nothing.
        r.model.settingsChanged(version: 5)
        await r.settle()
        XCTAssertEqual(r.paths().count, 2)
    }

    /// Scheduled sends only the mode (Link keeps the hours); a new start only `from`.
    func testEachChangeSendsOnlyItsField() async throws {
        let r = await loaded("settings_response_default.json")
        r.transport.answer("PATCH /v1/settings", body: settings(1, mode: "scheduled", from: "22:00"))
        r.model.settings.change(.mode(.scheduled))
        await r.settle()
        r.transport.answer("PATCH /v1/settings", body: settings(2, mode: "scheduled", from: "23:15"))
        r.model.settings.change(.from("23:15"))
        await r.settle()
        r.transport.answer("PATCH /v1/settings", body: settings(3, mode: "scheduled", from: "23:15", until: "06:30"))
        r.model.settings.change(.until("06:30"))
        await r.settle()
        let sent = try patches(r)
        XCTAssertEqual(sent.count, 3)
        XCTAssertEqual(sent, [patch(0, mode: "scheduled"), patch(1, from: "23:15"), patch(2, until: "06:30")])
        XCTAssertEqual(r.model.settings.shown, QuietHoursGroup(mode: "scheduled", from: "23:15", until: "06:30"))
    }

    /// The same start and end are refused here, and what's already set sends nothing.
    func testRefusedOrUnchangedChangesSendNothing() async {
        let r = await loaded()
        XCTAssertEqual(r.model.settings.check(.from("07:00"))?.message, "Start and end can't be the same.")
        XCTAssertEqual(r.model.settings.change(.from("07:00")), "Start and end can't be the same.")
        XCTAssertEqual(r.model.settings.error, "Start and end can't be the same.")
        XCTAssertNil(r.model.settings.check(.from("07:01")))
        XCTAssertNil(r.model.settings.change(.mode(.scheduled)))
        XCTAssertNil(r.model.settings.change(.until("07:00")))
        await r.settle()
        XCTAssertEqual(r.paths(), ["GET /v1/settings"])
        r.model.settings.dismissError()
        XCTAssertNil(r.model.settings.error)
    }

    /// The other phone changed the end meanwhile: read again, and send only the start, once more.
    func testA409ReadsAgainAndSendsTheOneChangeAgain() async throws {
        let r = await loaded()
        r.transport.answer("PATCH /v1/settings", status: 409, fixture: "error_settings_changed.json")
        r.transport.answer("GET /v1/settings", body: settings(5, until: "08:00", active: true))
        r.transport.answer("PATCH /v1/settings", body: settings(6, from: "23:00", until: "08:00"))
        XCTAssertNil(r.model.settings.change(.from("23:00")))
        await r.settle()
        XCTAssertEqual(r.paths(), ["GET /v1/settings", "PATCH /v1/settings", "GET /v1/settings", "PATCH /v1/settings"])
        XCTAssertEqual(try patches(r), [patch(4, from: "23:00"), patch(5, from: "23:00")], "the other phone's end stays")
        XCTAssertEqual(r.model.settings.settings?.version, 6)
        XCTAssertEqual(r.model.settings.shown, QuietHoursGroup(mode: "scheduled", from: "23:00", until: "08:00"))
        XCTAssertNil(r.model.settings.error)
    }

    /// Changed on another phone again: no third try; the screen shows Link's settings now.
    func testASecond409AsksToTryAgain() async throws {
        let r = await loaded()
        r.transport.answer("PATCH /v1/settings", status: 409, fixture: "error_settings_changed.json")
        r.transport.answer("GET /v1/settings", body: settings(5))
        r.transport.answer("PATCH /v1/settings", status: 409, fixture: "error_settings_changed.json")
        r.transport.answer("GET /v1/settings", body: settings(6, mode: "on", active: true))
        r.model.settings.change(.mode(.off))
        await r.settle()
        XCTAssertEqual(try patches(r).count, 2)
        XCTAssertEqual(r.model.settings.error, "Changed on another phone. Try again.")
        XCTAssertEqual(r.model.settings.settings?.version, 6)
        XCTAssertEqual(r.model.settings.shown?.mode, "on")
        XCTAssertFalse(r.model.settings.saving)

        // After the read, the change made again would conflict with the other phone's: refused here.
        r.transport.answer("PATCH /v1/settings", status: 409, fixture: "error_settings_changed.json")
        r.transport.answer("GET /v1/settings", body: settings(7, mode: "scheduled", from: "21:00", until: "06:00"))
        r.model.settings.change(.until("21:00"))
        await r.settle()
        XCTAssertEqual(r.model.settings.error, "Start and end can't be the same.", "checked again on the newer settings")
        XCTAssertEqual(try patches(r).count, 3)
    }

    func testRefusalsAndFailuresShowAnError() async {
        let r = await loaded()
        r.transport.answer("PATCH /v1/settings", status: 422, body: #"{"error":{"code":"invalid_field","message":"x","field":"quiet_hours.until"}}"#)
        r.model.settings.change(.until("06:00"))
        await r.settle()
        XCTAssertEqual(r.model.settings.error, "Link refused this change.", "no wire field on the screen")
        XCTAssertEqual(r.model.settings.shown?.until, "07:00", "back to Link's")
        XCTAssertTrue(r.logs.all.contains("settings change refused code=invalid_field field=quiet_hours.until"))

        r.model.settings.change(.mode(.off))
        await r.settle()
        XCTAssertEqual(r.model.settings.error, SettingsModel.unreachable)
        XCTAssertEqual(r.model.settings.shown?.mode, "scheduled")

        r.transport.answer("PATCH /v1/settings", status: 403, body: #"{"error":{"code":"device_disabled","message":"x"}}"#)
        r.model.settings.change(.mode(.off))
        await r.settle()
        XCTAssertEqual(r.model.settings.error, "This phone is paused on the server.")

        r.transport.answer("PATCH /v1/settings", status: 400, body: #"{"error":{"code":"bad_request","message":"x"}}"#)
        r.model.settings.change(.mode(.off))
        await r.settle()
        XCTAssertEqual(r.model.settings.error, "Link refused this change.", "no code on the screen")
        XCTAssertTrue(r.logs.all.contains("settings change refused code=bad_request"))

        // Opening the screen again forgets the old error and reads again.
        r.transport.answer("GET /v1/settings", fixture: "settings_response.json")
        r.model.settings.screenOpened()
        XCTAssertNil(r.model.settings.error)
        await r.settle()
        XCTAssertEqual(r.paths().last, "GET /v1/settings")
    }

    /// The `settings` event reads again only for another version.
    func testTheEventReadsANewVersion() async {
        let r = await loaded()
        r.model.settingsChanged(version: 4)
        await r.settle()
        XCTAssertEqual(r.paths(), ["GET /v1/settings"])
        let event = LinkEvent.decode(SSEEvent(id: "3", event: "settings", data: String(decoding: try! Repo.fixture("settings_event.json"), as: UTF8.self)))
        XCTAssertEqual(event, .settings(SettingsEvent(version: 5)))
        r.transport.answer("GET /v1/settings", body: settings(5, mode: "off"))
        r.model.settingsChanged(version: 5)
        await r.settle()
        XCTAssertEqual(r.paths(), ["GET /v1/settings", "GET /v1/settings"])
        XCTAssertEqual(r.model.settings.quietHours?.modeValue, .off)
        XCTAssertFalse(r.model.settings.quietHoursActive)

        let out = ModelRig()
        out.model.settingsChanged(version: 3)
        await out.settle()
        XCTAssertTrue(out.transport.requests.isEmpty, "signed out: nothing")
    }

    /// The engine hands the stream's `settings` event to the model.
    func testTheEngineForwardsTheEvent() async {
        let r = EngineRig()
        r.engine.setForeground(true)
        await r.settle()
        r.backend.emit(.settings(SettingsEvent(version: 5)))
        await r.settle()
        XCTAssertEqual(r.listener.settingsVersions, [5])
    }

    /// A `server.changed` notice shows (the system's words) and reads the settings again;
    /// a tap just opens Link. A change this app doesn't know reads them too.
    func testTheNoticeReadsTheSettings() async {
        let r = await loaded()
        r.transport.answer("GET /v1/settings", body: settings(5, mode: "on", active: true))
        let shown = await r.model.alertArrived(.server(change: .quietHoursOn))
        XCTAssertEqual(shown, .show)
        await r.settle()
        XCTAssertTrue(r.model.settings.quietHoursActive)
        XCTAssertEqual(r.model.settings.quietHours?.modeValue, .on)

        r.transport.answer("GET /v1/settings", body: settings(6, mode: "off"))
        await r.model.alertOpened(.server(change: .unknown))
        XCTAssertNil(r.model.route, "just opens Link")
        XCTAssertEqual(r.model.settings.quietHours?.modeValue, .off)
        XCTAssertEqual(r.paths(), ["GET /v1/settings", "GET /v1/settings", "GET /v1/settings"])

        let out = ModelRig()
        let outShown = await out.model.alertArrived(.server(change: .quietHoursOff))
        XCTAssertEqual(outShown, .show)
        await out.model.alertOpened(.server(change: .quietHoursOff))
        await out.settle()
        XCTAssertTrue(out.transport.requests.isEmpty)
    }

    /// At `changes_at` (on Link's clock, from the answer's Date) the settings are read once
    /// more, so the chip follows without a notice.
    func testReadsAgainAtChangesAt() async {
        let r = ModelRig(enrolled: true)
        r.model.settings.setForeground(true)
        // Link's clock runs 30 s ahead of this phone's; quiet hours start 10 min from Link's now.
        let linkNow = r.clock.now.addingTimeInterval(30)
        let starts = Timestamp.format(linkNow.addingTimeInterval(600))
        r.transport.answer(
            "GET /v1/settings", body: settings(4, active: false, changesAt: starts), headers: ["Date": Self.httpDate(linkNow)]
        )
        await r.model.settings.reload()
        XCTAssertFalse(r.model.settings.quietHoursActive)
        r.transport.answer("GET /v1/settings", body: settings(4, active: true, changesAt: Timestamp.format(linkNow.addingTimeInterval(36_000))))
        await advance(r, 595)
        XCTAssertEqual(r.paths().count, 1, "not before changes_at")
        await advance(r, 10)
        XCTAssertEqual(r.paths().count, 2, "at changes_at on Link's clock, and a little after")
        XCTAssertTrue(r.model.settings.quietHoursActive)

        // Turned off: no timer left.
        r.transport.answer("PATCH /v1/settings", body: settings(5, mode: "off"))
        r.model.settings.change(.mode(.off))
        await r.settle()
        await advance(r, 40_000)
        XCTAssertEqual(r.paths().count, 3)
    }

    /// The read at changes_at gave the same changes_at back (this phone's clock ahead of Link's
    /// without a Date): it tries again after a while, not in a loop.
    func testTheSameChangesAtWaitsBeforeReadingAgain() async {
        let r = ModelRig(enrolled: true)
        r.model.settings.setForeground(true)
        let at = Timestamp.format(r.clock.now.addingTimeInterval(60))
        r.transport.answer("GET /v1/settings", body: settings(4, changesAt: at))
        await r.model.settings.reload()
        r.transport.answer("GET /v1/settings", body: settings(4, changesAt: at))
        await advance(r, 62)
        XCTAssertEqual(r.paths().count, 2)
        r.transport.answer("GET /v1/settings", body: settings(4, active: true, changesAt: Timestamp.format(r.clock.now.addingTimeInterval(3_600))))
        await advance(r, 29)
        XCTAssertEqual(r.paths().count, 2, "waits")
        await advance(r, 2)
        XCTAssertEqual(r.paths().count, 3)
        XCTAssertTrue(r.model.settings.quietHoursActive)
    }

    func testSignOutForgetsTheSettings() async {
        let r = ModelRig(enrolled: true)
        r.model.settings.setForeground(true)
        r.transport.answer("GET /v1/settings", body: settings(4, active: true, changesAt: Timestamp.format(r.clock.now.addingTimeInterval(60))))
        await r.model.settings.reload()
        XCTAssertTrue(r.model.settings.quietHoursActive)
        r.model.signOutHere()
        XCTAssertNil(r.model.settings.settings)
        XCTAssertFalse(r.model.settings.available)
        XCTAssertFalse(r.model.settings.quietHoursActive)
        await advance(r, 120)
        XCTAssertEqual(r.paths(), ["GET /v1/settings"], "no timer left")
    }

    /// The read at changes_at failed: read again after 30 s, then 60, 120, 240 and at most
    /// 300 s, until one works; after that a failure waits 30 s again. Quiet hours on don't
    /// change by the clock, but a failed read then is tried again too (it may have been an
    /// event's).
    /// The read after a 409 fails: the change says why, and the settings are read again later,
    /// as after any failed read, so the other phone's change shows.
    func testAFailedReadAfterA409ReadsAgainLater() async throws {
        let r = ModelRig(enrolled: true)
        r.model.settings.setForeground(true)
        r.transport.answer("GET /v1/settings", body: settings(4))
        await r.model.settings.reload()
        r.transport.answer("PATCH /v1/settings", status: 409, fixture: "error_settings_changed.json")
        r.model.settings.change(.mode(.off))
        await r.settle()
        XCTAssertEqual(r.paths(), ["GET /v1/settings", "PATCH /v1/settings", "GET /v1/settings"])
        XCTAssertEqual(r.model.settings.error, SettingsModel.unreachable)
        XCTAssertFalse(r.model.settings.quietHoursActive)
        r.transport.answer("GET /v1/settings", body: settings(5, mode: "on", active: true))
        await advance(r, 29)
        XCTAssertEqual(r.paths().count, 3, "not before 30 s")
        await advance(r, 1)
        XCTAssertEqual(r.paths().count, 4, "read again after 30 s")
        XCTAssertTrue(r.model.settings.quietHoursActive, "the other phone's change shows")
        XCTAssertEqual(try patches(r).count, 1, "the change isn't sent again on its own")
    }

    /// A change answered "paused" after a failed read: Link answered, so the read again that
    /// the failed read set goes.
    func testAPausedChangeStopsTheReadAgain() async {
        let r = ModelRig(enrolled: true)
        r.model.settings.setForeground(true)
        r.transport.answer("GET /v1/settings", body: settings(4))
        await r.model.settings.reload()
        await r.model.settings.reload()
        XCTAssertEqual(r.model.settings.loadError, SettingsModel.unreachable)
        r.transport.answer("PATCH /v1/settings", status: 403, body: #"{"error":{"code":"device_disabled","message":"x"}}"#)
        r.model.settings.change(.mode(.off))
        await r.settle()
        XCTAssertEqual(r.model.settings.error, SettingsModel.paused)
        XCTAssertEqual(r.paths().count, 3)
        await advance(r, 3_600)
        XCTAssertEqual(r.paths().count, 3, "a paused phone isn't asked again")
    }

    func testAFailedReadInFrontReadsAgainLater() async {
        let r = ModelRig(enrolled: true)
        r.model.settings.setForeground(true)
        r.transport.answer("GET /v1/settings", body: settings(4, changesAt: Timestamp.format(r.clock.now.addingTimeInterval(60))))
        await r.model.settings.reload()
        // Nothing else is answered: every read fails until one is.
        await advance(r, 62)
        XCTAssertEqual(r.paths().count, 2, "the read at changes_at")
        XCTAssertEqual(r.model.settings.loadError, SettingsModel.unreachable)
        XCTAssertFalse(r.model.settings.quietHoursActive, "still the last answer")
        var reads = 2
        for wait: TimeInterval in [30, 60, 120, 240, 300, 300] {
            await advance(r, wait - 1)
            XCTAssertEqual(r.paths().count, reads, "not before \(wait) s")
            await advance(r, 1)
            reads += 1
            XCTAssertEqual(r.paths().count, reads, "again after \(wait) s")
        }

        r.transport.answer("GET /v1/settings", body: settings(4, active: true, changesAt: Timestamp.format(r.clock.now.addingTimeInterval(1_000))))
        await advance(r, 300)
        reads += 1
        XCTAssertEqual(r.paths().count, reads)
        XCTAssertTrue(r.model.settings.quietHoursActive, "the chip follows")
        XCTAssertNil(r.model.settings.loadError)
        await advance(r, 699)
        XCTAssertEqual(r.paths().count, reads, "the timer is set from the new changes_at, nothing else")
        await advance(r, 3)
        reads += 1
        XCTAssertEqual(r.paths().count, reads, "at changes_at")
        await advance(r, 29)
        XCTAssertEqual(r.paths().count, reads)
        await advance(r, 1)
        XCTAssertEqual(r.paths().count, reads + 1, "30 s again after an answer")

        let on = ModelRig(enrolled: true)
        on.model.settings.setForeground(true)
        on.transport.answer("GET /v1/settings", body: settings(4, mode: "on", active: true))
        await on.model.settings.reload()
        await on.model.settings.reload()
        XCTAssertEqual(on.model.settings.loadError, SettingsModel.unreachable)
        on.transport.answer("GET /v1/settings", body: settings(4, mode: "on", active: true))
        await advance(on, 3_600)
        XCTAssertEqual(on.paths().count, 3, "once more after 30 s, then nothing after the answer")
        XCTAssertNil(on.model.settings.loadError)

        // Two failures make the next wait 120 s; after the background it is 30 s again.
        await on.model.settings.reload()
        await advance(on, 30)
        XCTAssertEqual(on.paths().count, 5)
        on.model.settings.setForeground(false)
        on.model.settings.setForeground(true)
        await on.model.settings.reload()
        await advance(on, 29)
        XCTAssertEqual(on.paths().count, 6, "not before 30 s")
        await advance(on, 1)
        XCTAssertEqual(on.paths().count, 7, "the waits start over after the background")
    }

    /// Off, in front: the other phone turns quiet hours on, and the event's read fails. It is
    /// read again after 30 s, doubling, until one works, so the chip follows without a notice.
    /// A paused phone and an older Link aren't asked again.
    func testAFailedEventReadIsTriedAgainUntilTheChipFollows() async {
        let r = ModelRig(enrolled: true)
        r.model.settings.setForeground(true)
        r.transport.answer("GET /v1/settings", fixture: "settings_response_default.json")
        await r.model.settings.reload()
        r.model.settingsChanged(version: 1)
        await r.settle()
        XCTAssertEqual(r.paths().count, 2)
        XCTAssertEqual(r.model.settings.loadError, SettingsModel.unreachable)
        XCTAssertFalse(r.model.settings.quietHoursActive)
        await advance(r, 29)
        XCTAssertEqual(r.paths().count, 2, "not before 30 s")
        await advance(r, 1)
        XCTAssertEqual(r.paths().count, 3, "again after 30 s")
        r.transport.answer("GET /v1/settings", body: settings(1, mode: "on", active: true))
        await advance(r, 59)
        XCTAssertEqual(r.paths().count, 3, "not before 60 s")
        await advance(r, 1)
        XCTAssertEqual(r.paths().count, 4, "again after 60 s")
        XCTAssertTrue(r.model.settings.quietHoursActive, "the chip follows")
        XCTAssertNil(r.model.settings.loadError)
        await advance(r, 3_600)
        XCTAssertEqual(r.paths().count, 4, "on has no changes_at: nothing more")

        // Paused: Link answered; a read again already set goes, and none follows.
        await r.model.settings.reload()
        XCTAssertEqual(r.model.settings.loadError, SettingsModel.unreachable)
        r.transport.answer("GET /v1/settings", status: 403, body: #"{"error":{"code":"device_disabled","message":"x"}}"#)
        await r.model.settings.reload()
        XCTAssertEqual(r.model.settings.loadError, SettingsModel.paused)
        await advance(r, 3_600)
        XCTAssertEqual(r.paths().count, 6, "a paused phone isn't asked again")

        // An older Link: the same.
        await r.model.settings.reload()
        XCTAssertEqual(r.model.settings.loadError, SettingsModel.unreachable)
        r.transport.answer("GET /v1/settings", status: 404, body: #"{"error":{"code":"not_found","message":"x"}}"#)
        await r.model.settings.reload()
        XCTAssertTrue(r.model.settings.notFound)
        await advance(r, 3_600)
        XCTAssertEqual(r.paths().count, 8, "an older Link isn't asked again")
    }

    /// Nothing reads in the background: not at changes_at, not after a failed read, not from
    /// an answer that came there. In front again, the foreground read sets the timer again.
    func testNoTimerInTheBackground() async {
        let r = ModelRig(enrolled: true)
        r.model.settings.setForeground(true)
        r.transport.answer("GET /v1/settings", body: settings(4, changesAt: Timestamp.format(r.clock.now.addingTimeInterval(60))))
        await r.model.settings.reload()
        r.model.foreground(false)
        await advance(r, 600)
        XCTAssertEqual(r.paths(), ["GET /v1/settings"], "no read at changes_at in the background")

        await r.model.settings.reload()
        XCTAssertEqual(r.model.settings.loadError, SettingsModel.unreachable)
        await advance(r, 600)
        XCTAssertEqual(r.paths().count, 2, "no read again after a failure in the background")

        r.transport.answer("GET /v1/settings", body: settings(4, changesAt: Timestamp.format(r.clock.now.addingTimeInterval(60))))
        await r.model.settings.reload()
        await advance(r, 600)
        XCTAssertEqual(r.paths().count, 3, "an answer in the background sets no timer")

        func settingsReads() -> Int { r.paths().filter { $0 == "GET /v1/settings" }.count }
        r.transport.answer("GET /v1/settings", body: settings(4, active: true, changesAt: Timestamp.format(r.clock.now.addingTimeInterval(120))))
        r.model.foreground(true)
        await r.settle()
        XCTAssertEqual(settingsReads(), 4, "read once on coming to the front")
        XCTAssertTrue(r.model.settings.quietHoursActive)
        r.transport.answer("GET /v1/settings", body: settings(4, active: false, changesAt: Timestamp.format(r.clock.now.addingTimeInterval(36_000))))
        await advance(r, 121)
        XCTAssertEqual(settingsReads(), 4)
        await advance(r, 2)
        XCTAssertEqual(settingsReads(), 5, "and at changes_at again")
        XCTAssertFalse(r.model.settings.quietHoursActive)
    }

    /// A read that began before a change was saved doesn't put the older settings back.
    func testAnOlderReadDoesntUndoAChange() async {
        let r = await loaded()
        let gate = Gate()
        r.transport.hold("GET /v1/settings", until: gate)
        r.transport.answer("GET /v1/settings", fixture: "settings_response.json")
        r.transport.answer("PATCH /v1/settings", body: settings(5, mode: "off"))
        r.model.settings.reloadSoon()
        while r.paths().count < 2 { await Task.yield() }
        r.model.settings.change(.mode(.off))
        while r.model.settings.saving { await Task.yield() }
        XCTAssertEqual(r.model.settings.settings?.version, 5)
        gate.release()
        await r.settle()
        XCTAssertEqual(r.model.settings.settings?.version, 5)
        XCTAssertEqual(r.model.settings.quietHours?.modeValue, .off)
    }

    /// This phone turned quiet hours on, and its answer (version 5) is late; the other phone
    /// then turned them off (version 6), read through its event first. The late answer doesn't
    /// put On back. A read on its own still takes a lower version (a restored server).
    func testALateChangeAnswerDoesntUndoANewerRead() async {
        let r = await loaded()
        let gate = Gate()
        r.transport.hold("PATCH /v1/settings", until: gate)
        r.transport.answer("PATCH /v1/settings", body: settings(5, mode: "on", active: true))
        r.transport.answer("GET /v1/settings", body: settings(6, mode: "off"))
        XCTAssertNil(r.model.settings.change(.mode(.on)))
        await until { r.paths().count == 2 }
        r.model.settingsChanged(version: 6)
        await until { r.model.settings.settings?.version == 6 }
        XCTAssertEqual(r.model.settings.settings?.version, 6)
        gate.release()
        await r.settle()
        XCTAssertEqual(r.paths(), ["GET /v1/settings", "PATCH /v1/settings", "GET /v1/settings"])
        XCTAssertEqual(r.model.settings.settings?.version, 6, "the late answer is dropped")
        XCTAssertEqual(r.model.settings.quietHours?.modeValue, .off)
        XCTAssertFalse(r.model.settings.quietHoursActive, "the chip shows what the other phone set")
        XCTAssertFalse(r.model.settings.saving)
        XCTAssertNil(r.model.settings.pending)
        XCTAssertNil(r.model.settings.error)

        r.transport.answer("GET /v1/settings", body: settings(2, mode: "on", active: true))
        await r.model.settings.reload()
        XCTAssertEqual(r.model.settings.settings?.version, 2, "a restored server's lower version")
        XCTAssertTrue(r.model.settings.quietHoursActive)
    }

    /// This phone turned quiet hours on (its answer, version 5, is late); the other phone then
    /// turned them off (version 6), but the read for that event failed. The late answer is the
    /// only one taken since, and taking it stopped the read again after the failure: the phone
    /// kept showing On. Now an answer older than an announced version reads again.
    func testALateChangeAnswerAfterAFailedEventReadReadsAgain() async {
        let r = await loaded()
        r.model.settings.setForeground(true)
        let gate = Gate()
        r.transport.hold("PATCH /v1/settings", until: gate)
        r.transport.answer("PATCH /v1/settings", body: settings(5, mode: "on", active: true))
        XCTAssertNil(r.model.settings.change(.mode(.on)))
        await until { r.paths().count == 2 }
        // The event's read finds no answer: Link can't be reached for a moment.
        r.model.settingsChanged(version: 6)
        await until { r.model.settings.loadError != nil }
        XCTAssertEqual(r.model.settings.loadError, SettingsModel.unreachable)
        r.transport.answer("GET /v1/settings", body: settings(6, mode: "off"))
        gate.release()
        await r.settle()
        XCTAssertEqual(r.paths(), ["GET /v1/settings", "PATCH /v1/settings", "GET /v1/settings", "GET /v1/settings"])
        XCTAssertEqual(r.model.settings.settings?.version, 6, "the other phone's change is read")
        XCTAssertEqual(r.model.settings.quietHours?.modeValue, .off)
        XCTAssertFalse(r.model.settings.quietHoursActive, "the chip shows what the other phone set")
        XCTAssertNil(r.model.settings.loadError)
        XCTAssertFalse(r.model.settings.saving)

        // Caught up: the next answer to a change of this phone's own reads nothing more.
        r.transport.answer("PATCH /v1/settings", body: settings(7, mode: "on", active: true))
        XCTAssertNil(r.model.settings.change(.mode(.on)))
        await r.settle()
        XCTAssertEqual(r.paths().count, 5)
        XCTAssertEqual(r.model.settings.settings?.version, 7)
    }

    /// After a 409 the read again is late, and the other phone's next change (version 7) was
    /// read first: the late read (version 5) doesn't replace it, and the change is made on 7.
    func testALateReadAfterA409DoesntUndoANewerRead() async throws {
        let r = await loaded()
        let gate = Gate()
        r.transport.answer("PATCH /v1/settings", status: 409, fixture: "error_settings_changed.json")
        r.transport.hold("GET /v1/settings", until: gate)
        r.transport.answer("GET /v1/settings", body: settings(7, until: "08:00"))
        r.transport.answer("GET /v1/settings", body: settings(5, until: "06:00"))
        r.transport.answer("PATCH /v1/settings", body: settings(8, from: "23:00", until: "08:00"))
        XCTAssertNil(r.model.settings.change(.from("23:00")))
        await until { r.paths().count == 3 }
        r.model.settingsChanged(version: 7)
        await until { r.model.settings.settings?.version == 7 }
        XCTAssertEqual(r.model.settings.settings?.version, 7)
        gate.release()
        await r.settle()
        XCTAssertEqual(try patches(r), [patch(4, from: "23:00"), patch(7, from: "23:00")], "made on version 7, not the late 5")
        XCTAssertEqual(r.model.settings.settings?.version, 8)
        XCTAssertEqual(r.model.settings.shown, QuietHoursGroup(mode: "scheduled", from: "23:00", until: "08:00"))
        XCTAssertNil(r.model.settings.error)
    }

    /// The screen opened (a slow read), then a change worked: that read failing afterwards
    /// doesn't put an error over the change. A read that fails on its own still says so.
    func testALateFailedReadDoesntHideAChangeThatWorked() async {
        let r = await loaded()
        let gate = Gate()
        r.transport.hold("GET /v1/settings", until: gate)
        r.transport.answer("PATCH /v1/settings", body: settings(5, mode: "on", active: true))
        r.model.settings.screenOpened()
        await until { r.paths().count == 2 }
        XCTAssertNil(r.model.settings.change(.mode(.on)))
        await until { !r.model.settings.saving }
        XCTAssertEqual(r.model.settings.settings?.version, 5)
        r.transport.answer("GET /v1/settings", status: 500, body: #"{"error":{"code":"internal","message":"x"}}"#)
        gate.release()
        await r.settle()
        XCTAssertEqual(r.paths(), ["GET /v1/settings", "GET /v1/settings", "PATCH /v1/settings"])
        XCTAssertNil(r.model.settings.loadError, "the change that worked stands")
        XCTAssertNil(r.model.settings.error)
        XCTAssertTrue(r.model.settings.quietHoursActive)

        r.transport.answer("GET /v1/settings", status: 500, body: #"{"error":{"code":"internal","message":"x"}}"#)
        await r.model.settings.reload()
        XCTAssertEqual(r.model.settings.loadError, "The Link server had a problem. Try again.")
        XCTAssertEqual(r.model.settings.settings?.version, 5, "the last answer stays")
    }

    /// A `settings` event in the same turn as a read's answer, after that read last looked
    /// for another: the event's reload doesn't wait on the finished read and skip its own.
    func testAnEventAsAReadEndsStillReads() async {
        let transport = FakeTransport()
        let hook = Hook()
        let s = SettingsModel(clock: FakeClock()) { line in
            guard line.hasPrefix("settings loaded") else { return }
            MainActor.assumeIsolated { hook.fire() }
        }
        s.api = { LinkAPI(baseURL: URL(string: "https://10.42.0.40:8443/")!, transport: transport, token: { "t" }) }
        transport.answer("GET /v1/settings", fixture: "settings_response_default.json")
        transport.answer("GET /v1/settings", body: settings(1, mode: "on", active: true))
        // The other phone turned quiet hours on; its event comes as the first answer is taken.
        hook.action = { s.changed(version: 1) }
        await s.reload()
        await s.settle()
        XCTAssertEqual(transport.requests.count, 2, "the event's read")
        XCTAssertEqual(s.settings?.version, 1)
        XCTAssertTrue(s.quietHoursActive)
    }

    /// Runs `action` once, from the model's log (on the main actor).
    @MainActor
    private final class Hook {
        var action: (@MainActor () -> Void)?
        func fire() {
            let a = action
            action = nil
            a?()
        }
    }

    /// Lets the model's tasks run until `done` (a bounded number of turns).
    private func until(_ done: () -> Bool) async {
        for _ in 0..<5_000 {
            if done() { return }
            await Task.yield()
        }
    }

    static func httpDate(_ date: Date) -> String {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.timeZone = TimeZone(identifier: "GMT")
        f.dateFormat = "EEE, dd MMM yyyy HH:mm:ss 'GMT'"
        return f.string(from: date)
    }
}
