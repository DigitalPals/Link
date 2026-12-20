import Foundation
import XCTest
@testable import LinkKit

/// The Pixel's battery care (docs/server-settings.md B): the vectors shared with Go and
/// Android, the fixtures, the words, and changes through the settings model.
final class BatteryCareRulesTests: XCTestCase {
    private struct Vectors: Decodable {
        struct Refusal: Decodable {
            var status: Int
            var code: String
            var field: String
        }

        struct PatchCase: Decodable {
            var about: String
            var stored: BatteryCare
            var patch: BatteryCarePatch?
            var want: BatteryCare?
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
        let vectors = try LinkJSON.decode(Vectors.self, from: try Repo.data("server/callsvc/contract/testdata/battery_care_rules.json"))
        XCTAssertGreaterThan(vectors.patchCases.count, 15)
        for c in vectors.patchCases {
            XCTAssertTrue((c.want == nil) != (c.error == nil), "\(c.about): exactly one of want and error")
            switch BatteryCareRules.merge(c.stored, c.patch) {
            case .success(let merged):
                XCTAssertEqual(merged, c.want, c.about)
                XCTAssertNil(c.error, "\(c.about): should be refused on \(c.error?.field ?? "")")
                XCTAssertEqual(BatteryCareRules.notice(c.stored, merged)?.rawValue, c.notice, c.about)
            case .failure(let refusal):
                XCTAssertEqual(c.error?.status, 422, c.about)
                XCTAssertEqual(c.error?.code, "invalid_field", c.about)
                XCTAssertEqual(refusal.field, c.error?.field, c.about)
                XCTAssertNil(c.notice, c.about)
            }
        }
    }

    func testLevels() {
        XCTAssertEqual(BatteryCareRules.levels, [60, 65, 70, 75, 80, 85, 90, 95])
        XCTAssertTrue(BatteryCareRules.levels.allSatisfy(BatteryCareRules.validLimit))
        for bad in [55, 59, 61, 82, 96, 100, 0, -80] { XCTAssertFalse(BatteryCareRules.validLimit(bad), "\(bad)") }
        XCTAssertEqual(BatteryCareRules.defaultCare, BatteryCare(enabled: true, limitPercent: 80))
        XCTAssertEqual(SettingsRefusal(field: "battery_care.limit_percent", reason: .limit).message, "Choose a level from 60% to 95%.")
    }

    func testTheFixtures() throws {
        let s = try LinkJSON.decode(SettingsResponse.self, from: try Repo.fixture("settings_response.json"))
        XCTAssertEqual(s.batteryCare, BatteryCare(enabled: true, limitPercent: 85))
        let fresh = try LinkJSON.decode(SettingsResponse.self, from: try Repo.fixture("settings_response_default.json"))
        XCTAssertEqual(fresh.batteryCare, BatteryCareRules.defaultCare, "a new server: on at 80")
        let patch = try LinkJSON.decode(SettingsPatchRequest.self, from: try Repo.fixture("settings_patch_battery_care_request.json"))
        XCTAssertEqual(patch, SettingsPatchRequest(version: 4, batteryCare: BatteryCarePatch(limitPercent: 85)))
        XCTAssertNil(patch.quietHours)
        // A server from before battery care: the group is absent, and the row hides.
        let older = try LinkJSON.decode(SettingsResponse.self, from: Data("""
            {"version":3,"time_zone":"Europe/Amsterdam","quiet_hours":{"mode":"off","from":"22:00","until":"07:00","active":false}}
            """.utf8))
        XCTAssertNil(older.batteryCare)
        // Written back without the group too (the tests' fake answers).
        XCTAssertFalse(String(decoding: try LinkJSON.encode(older), as: UTF8.self).contains("battery_care"))
    }

    /// Each change sends only its field, in its own group.
    func testAChangeIsOneField() throws {
        func json(_ change: BatteryCareChange) throws -> String {
            String(decoding: try LinkJSON.encode(SettingsChange.batteryCare(change).request(version: 4)), as: UTF8.self)
        }
        XCTAssertEqual(try json(.enabled(false)), #"{"battery_care":{"enabled":false},"version":4}"#)
        XCTAssertEqual(try json(.limit(85)), #"{"battery_care":{"limit_percent":85},"version":4}"#)
    }

    func testWords() {
        XCTAssertEqual(BatteryCareRules.summary(BatteryCare(enabled: true, limitPercent: 80)), "Limited to 80%")
        XCTAssertEqual(BatteryCareRules.summary(BatteryCare(enabled: false, limitPercent: 80)), "Off: charges to 100%")
        XCTAssertTrue(BatteryCareRules.why.contains("always plugged in"))
    }
}

@MainActor
final class BatteryCareModelTests: XCTestCase {
    private func settings(_ version: Int64, care: BatteryCare? = BatteryCare(enabled: true, limitPercent: 85)) -> String {
        let s = SettingsResponse(version: version, quietHours: QuietHours(mode: "off"), batteryCare: care)
        return String(decoding: try! LinkJSON.encode(s), as: UTF8.self)
    }

    private func patches(_ r: ModelRig) throws -> [SettingsPatchRequest] {
        try r.transport.requests.filter { $0.method == "PATCH" && $0.url.path == "/v1/settings" }
            .map { try LinkJSON.decode(SettingsPatchRequest.self, from: $0.body ?? Data()) }
    }

    private func loaded(_ fixture: String = "settings_response.json") async -> ModelRig {
        let r = ModelRig(enrolled: true)
        r.transport.answer("GET /v1/settings", fixture: fixture)
        await r.model.settings.reload()
        return r
    }

    func testShownFromLinkAndHiddenWithoutTheGroup() async {
        let r = await loaded()
        XCTAssertEqual(r.model.settings.batteryCare, BatteryCare(enabled: true, limitPercent: 85))
        XCTAssertEqual(r.model.settings.shownBatteryCare, r.model.settings.batteryCare)
        r.transport.answer("GET /v1/settings", body: settings(5, care: nil))
        await r.model.settings.reload()
        XCTAssertNil(r.model.settings.batteryCare, "an older Link: the row hides")
        XCTAssertTrue(r.model.settings.available, "quiet hours stay")
        XCTAssertEqual(r.model.settings.change(BatteryCareChange.enabled(false)), SettingsModel.unreachable)
        await r.settle()
        XCTAssertEqual(r.paths().filter { $0.hasPrefix("PATCH") }, [])
    }

    /// Turning it off shows at once and sends only `enabled`, from Link's version; the limit stays.
    func testTurningOffSendsEnabledAlone() async throws {
        let r = await loaded()
        let gate = Gate()
        r.transport.hold("PATCH /v1/settings", until: gate)
        r.transport.answer("PATCH /v1/settings", body: settings(5, care: BatteryCare(enabled: false, limitPercent: 85)))
        XCTAssertNil(r.model.settings.change(BatteryCareChange.enabled(false)))
        XCTAssertTrue(r.model.settings.saving)
        XCTAssertEqual(r.model.settings.pendingBatteryCare, .enabled(false))
        XCTAssertNil(r.model.settings.pending, "not a quiet hours change")
        XCTAssertEqual(r.model.settings.shownBatteryCare, BatteryCare(enabled: false, limitPercent: 85), "shown before Link answers")
        XCTAssertEqual(r.model.settings.batteryCare?.enabled, true, "Link's own until then")
        XCTAssertNil(r.model.settings.change(.mode(.on)), "one change at a time, in either group")
        for _ in 0..<50 { await Task.yield() }
        gate.release()
        await r.settle()
        XCTAssertEqual(try patches(r), [SettingsPatchRequest(version: 4, batteryCare: BatteryCarePatch(enabled: false))])
        XCTAssertFalse(r.model.settings.saving)
        XCTAssertNil(r.model.settings.pendingBatteryCare)
        XCTAssertEqual(r.model.settings.batteryCare, BatteryCare(enabled: false, limitPercent: 85))
    }

    /// A level that isn't 60–95 in steps of 5, or the one already set, sends nothing.
    func testRefusedOrUnchangedSendNothing() async {
        let r = await loaded()
        XCTAssertEqual(r.model.settings.change(BatteryCareChange.limit(82)), "Choose a level from 60% to 95%.")
        XCTAssertEqual(r.model.settings.error, "Choose a level from 60% to 95%.")
        XCTAssertNil(r.model.settings.change(BatteryCareChange.limit(85)))
        XCTAssertNil(r.model.settings.change(BatteryCareChange.enabled(true)))
        await r.settle()
        XCTAssertEqual(r.paths(), ["GET /v1/settings"])
    }

    /// Changed on another phone meanwhile (quiet hours there): read again and send the one
    /// change once more, from the newer version, as for quiet hours.
    func testA409ReadsAgainAndSendsTheOneChangeAgain() async throws {
        let r = await loaded()
        r.transport.answer("PATCH /v1/settings", status: 409, fixture: "error_settings_changed.json")
        r.transport.answer("GET /v1/settings", body: settings(5))
        r.transport.answer("PATCH /v1/settings", body: settings(6, care: BatteryCare(enabled: true, limitPercent: 70)))
        XCTAssertNil(r.model.settings.change(BatteryCareChange.limit(70)))
        await r.settle()
        XCTAssertEqual(r.paths(), ["GET /v1/settings", "PATCH /v1/settings", "GET /v1/settings", "PATCH /v1/settings"])
        XCTAssertEqual(try patches(r).map(\.version), [4, 5])
        XCTAssertEqual(try patches(r).map(\.batteryCare), [BatteryCarePatch(limitPercent: 70), BatteryCarePatch(limitPercent: 70)])
        XCTAssertEqual(r.model.settings.batteryCare?.limitPercent, 70)
        XCTAssertNil(r.model.settings.error)

        // The other phone set the same level meanwhile: nothing more to send.
        r.transport.answer("PATCH /v1/settings", status: 409, fixture: "error_settings_changed.json")
        r.transport.answer("GET /v1/settings", body: settings(7, care: BatteryCare(enabled: true, limitPercent: 90)))
        XCTAssertNil(r.model.settings.change(BatteryCareChange.limit(90)))
        await r.settle()
        XCTAssertEqual(try patches(r).count, 3)
        XCTAssertEqual(r.model.settings.batteryCare?.limitPercent, 90)
        XCTAssertNil(r.model.settings.error)
    }

    /// Refused by Link: the error, and the row goes back to Link's settings.
    func testARefusalShowsAnError() async {
        let r = await loaded()
        r.transport.answer("PATCH /v1/settings", status: 422, body: #"{"error":{"code":"invalid_field","message":"x","field":"battery_care.limit_percent"}}"#)
        r.model.settings.change(BatteryCareChange.limit(60))
        await r.settle()
        XCTAssertEqual(r.model.settings.error, SettingsModel.changeRefused)
        XCTAssertEqual(r.model.settings.batteryCareError, SettingsModel.changeRefused, "shown in the Pixel battery section")
        XCTAssertNil(r.model.settings.quietHoursError, "not on the Quiet hours screen")
        XCTAssertEqual(r.model.settings.shownBatteryCare?.limitPercent, 85)
        XCTAssertTrue(r.logs.all.contains("settings change refused code=invalid_field field=battery_care.limit_percent"))
    }

    /// A battery care notice reads the settings again, like a quiet hours one.
    func testTheNoticeReadsTheSettings() async {
        let r = await loaded()
        r.transport.answer("GET /v1/settings", body: settings(5, care: BatteryCare(enabled: false, limitPercent: 85)))
        let shown = await r.model.alertArrived(.server(change: .batteryCareOff))
        XCTAssertEqual(shown, .show)
        await r.settle()
        XCTAssertEqual(r.model.settings.batteryCare?.enabled, false)
        XCTAssertEqual(r.paths(), ["GET /v1/settings", "GET /v1/settings"])
    }
}
