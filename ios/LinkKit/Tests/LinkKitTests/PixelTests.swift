import Foundation
import XCTest
@testable import LinkKit

/// Settings › Gateway › This Pixel (contract 4.10, docs/pixel-management.md): the wire, the
/// saved choices against what the Pixel reports, the words, and the model's reads and changes.
/// Make variants for the cases beyond the shared fixtures.
enum PixelJSON {
    static let revision = "0123456789abcdef"

    static let report = #"""
        {"revision":"0123456789abcdef","silent":"applied","screen":"changed","media":"off","consent":true,"root":true,
         "unlocked":true,"spam":false,"standby":false,"display":"off","screen_on_s":90,"wakes":3,"power":"ok","temp_deci_c":264}
        """#

    static let management = #"{"revision":"0123456789abcdef","silent":true,"screen":true,"media":false,"report":\#(report)}"#

    /// A paired Pixel's status with `management` (nil: a Link from before it), its report
    /// `fresh` or 30 s old.
    static func status(_ management: String? = PixelJSON.management, fresh: Bool = true, state: String = "paired") -> String {
        var parts = [
            #""state":"\#(state)""#, #""switches":{"calls":true,"sms":true}"#, #""selected":{"calls":true,"sms":true}"#,
            #""calls":"ready""#, #""sms":"ready""#, #""last_seen_at":"2033-05-18T03:33:16Z""#, #""app_version":"0.19.0""#,
        ]
        if fresh {
            parts.append(#""pixel":{"selection":"matched","network":"ready","incoming_sip":"ready","audio":"ready","sms":"ready","age_s":4}"#)
        }
        if let management { parts.append(#""management":\#(management)"#) }
        return "{" + parts.joined(separator: ",") + "}"
    }

    /// `management` with the given choices and report states.
    static func management(
        revision: String = PixelJSON.revision, silent: Bool = true, screen: Bool = true, media: Bool = false,
        reportRevision: String? = PixelJSON.revision,
        states: (String, String, String) = ("applied", "applied", "off"), consent: Bool = true
    ) -> String {
        let report = reportRevision.map {
            #","report":{"revision":"\#($0)","silent":"\#(states.0)","screen":"\#(states.1)","media":"\#(states.2)","consent":\#(consent),"#
                + #""root":true,"unlocked":true,"spam":false,"standby":false,"display":"off","screen_on_s":90,"wakes":3,"power":"ok"}"#
        } ?? ""
        return #"{"revision":"\#(revision)","silent":\#(silent),"screen":\#(screen),"media":\#(media)\#(report)}"#
    }

    static func decode(_ json: String) throws -> GatewayStatus {
        try LinkJSON.decode(GatewayStatus.self, from: Data(json.utf8))
    }
}

final class PixelRulesTests: XCTestCase {
    func testTheStatusAndItsManagement() throws {
        let g = try LinkJSON.decode(GatewayStatus.self, from: Repo.fixture("gateway_status_managed.json"))
        XCTAssertEqual(g.stateValue, .paired)
        XCTAssertEqual(g.pixel?.ageS, 4)
        let m = try XCTUnwrap(g.managed)
        XCTAssertEqual(m.revision, PixelJSON.revision)
        XCTAssertEqual([m.silent, m.screen, m.media], [true, true, false])
        let r = try XCTUnwrap(m.report)
        XCTAssertEqual(PixelSetting.allCases.map(r.state), [.applied, .changed, .off])
        XCTAssertEqual([r.consent, r.root, r.unlocked, r.spam, r.standby], [true, true, true, false, false])
        XCTAssertEqual(r.displayValue, .off)
        XCTAssertEqual(r.powerValue, .ok)
        XCTAssertEqual(r.screenOnS, 90)
        XCTAssertEqual(r.wakes, 3)
        XCTAssertEqual(r.tempDeciC, 264)
        // The temperature is optional; the report only comes while the Pixel's report is fresh.
        let noTemp = try LinkJSON.decode(PixelManagementReport.self, from: Data(PixelJSON.report.replacingOccurrences(of: #","temp_deci_c":264"#, with: "").utf8))
        XCTAssertNil(noTemp.tempDeciC)
        XCTAssertNil(try XCTUnwrap(try PixelJSON.decode(PixelJSON.status(PixelJSON.management(reportRevision: nil), fresh: false)).managed).report)
        // States this app doesn't know are unknown.
        let later = try XCTUnwrap(try PixelJSON.decode(PixelJSON.status(PixelJSON.management(states: ("dimmed", "applied", "off")))).managed?.report)
        XCTAssertEqual(later.state(.silent), .unknown)
        var odd = later
        odd.display = "flickering"
        odd.power = "solar"
        XCTAssertEqual(odd.displayValue, .unknown)
        XCTAssertEqual(odd.powerValue, .unknown)
    }

    /// An older Link sends no `management`; only a paired Pixel has it.
    func testOnlyAPairedPixelOnANewerLinkIsManaged() throws {
        XCTAssertNil(try PixelJSON.decode(PixelJSON.status(nil)).managed)
        XCTAssertNil(try PixelJSON.decode(PixelJSON.status(state: "legacy_trial")).managed)
        XCTAssertNil(try PixelJSON.decode(#"{"state":"empty","switches":{"calls":false,"sms":false},"selected":{"calls":true,"sms":true},"calls":"off","sms":"off"}"#).managed)
        XCTAssertNotNil(try PixelJSON.decode(PixelJSON.status()).managed)
    }

    /// Each change sends the revision and only what changed, inside `management` alone.
    func testAChangeIsOneField() throws {
        func json(_ change: PixelChange) throws -> String {
            String(decoding: try LinkJSON.encode(change.request(revision: PixelJSON.revision)), as: UTF8.self)
        }
        XCTAssertEqual(try json(.set(.silent, true)), #"{"management":{"revision":"0123456789abcdef","silent":true}}"#)
        XCTAssertEqual(try json(.set(.screen, false)), #"{"management":{"revision":"0123456789abcdef","screen":false}}"#)
        XCTAssertEqual(try json(.set(.media, true)), #"{"management":{"media":true,"revision":"0123456789abcdef"}}"#)
        XCTAssertEqual(try json(.reapply), #"{"management":{"reapply":true,"revision":"0123456789abcdef"}}"#)
        XCTAssertEqual(try json(.restore), #"{"management":{"media":false,"revision":"0123456789abcdef","screen":false,"silent":false}}"#)
    }

    func testWhatAChangeDoesToTheChoices() {
        let m = PixelManagement(revision: PixelJSON.revision, silent: true, screen: false, media: true)
        XCTAssertEqual(PixelChange.set(.screen, true).applied(to: m), PixelManagement(revision: PixelJSON.revision, silent: true, screen: true, media: true))
        XCTAssertEqual(PixelChange.restore.applied(to: m), PixelManagement(revision: PixelJSON.revision))
        XCTAssertEqual(PixelChange.reapply.applied(to: m), m)
        XCTAssertTrue(PixelChange.set(.silent, true).unchanged(on: m))
        XCTAssertFalse(PixelChange.set(.silent, false).unchanged(on: m))
        XCTAssertFalse(PixelChange.reapply.unchanged(on: m), "applying again always sends")
        XCTAssertFalse(PixelChange.restore.unchanged(on: m))
        XCTAssertTrue(PixelChange.restore.unchanged(on: PixelManagement(revision: PixelJSON.revision)), "nothing on to restore")
    }

    /// The saved choice against the Pixel's report.
    func testSavedAgainstActual() throws {
        func actual(_ s: PixelSetting, _ json: String, fresh: Bool = true) throws -> PixelRules.Actual {
            PixelRules.actual(s, try XCTUnwrap(try PixelJSON.decode(PixelJSON.status(json, fresh: fresh)).managed), pixelFresh: fresh)
        }
        let example = PixelJSON.management
        XCTAssertEqual(try actual(.silent, example), .applied)
        XCTAssertEqual(try actual(.screen, example), .changed, "changed by hand on the Pixel")
        XCTAssertEqual(try actual(.media, example), .off)
        XCTAssertEqual(try actual(.silent, example, fresh: false), .notCurrent)
        XCTAssertEqual(try actual(.silent, PixelJSON.management(states: ("unavailable", "off", "off"), consent: false)), .needsConsent)
        // Another revision: the Pixel hasn't caught up.
        let behind = PixelJSON.management(revision: "fedcba9876543210", media: true)
        XCTAssertEqual(try actual(.silent, behind), .pending)
        XCTAssertEqual(try actual(.media, behind), .pending)
        XCTAssertEqual(try actual(.silent, PixelJSON.management(revision: "fedcba9876543210", silent: false)), .restoring)
        // Saved on, not applied yet; or waiting for the owner's OK on the Pixel.
        XCTAssertEqual(try actual(.silent, PixelJSON.management(states: ("pending", "applied", "off"))), .pending)
        XCTAssertEqual(try actual(.silent, PixelJSON.management(states: ("off", "applied", "off")), fresh: true), .pending)
        XCTAssertEqual(try actual(.silent, PixelJSON.management(states: ("off", "off", "off"), consent: false)), .needsConsent)
        XCTAssertEqual(try actual(.media, PixelJSON.management(states: ("off", "off", "off"), consent: false)), .off, "saved off needs nothing")
        // Unavailable on this Pixel, unknown, and saved off while still applied.
        XCTAssertEqual(try actual(.media, PixelJSON.management(media: true, states: ("applied", "applied", "unavailable"))), .unavailable)
        XCTAssertEqual(try actual(.silent, PixelJSON.management(states: ("dimmed", "applied", "off"))), .unknown)
        XCTAssertEqual(try actual(.silent, PixelJSON.management(silent: false, states: ("applied", "applied", "off"))), .restoring)
        XCTAssertEqual(try actual(.silent, PixelJSON.management(silent: false, states: ("changed", "applied", "off"))), .off)
        XCTAssertEqual(try actual(.silent, PixelJSON.management(silent: false, states: ("unavailable", "applied", "off"))), .unavailable)
        // No report: an older Link Gateway that reports to Link, or the Pixel offline.
        XCTAssertEqual(try actual(.silent, PixelJSON.management(reportRevision: nil), fresh: true), .notReported)
        XCTAssertEqual(try actual(.silent, PixelJSON.management(reportRevision: nil), fresh: false), .notCurrent)
    }

    func testTheWords() throws {
        XCTAssertEqual(PixelRules.name(.silent), "Silence this Pixel")
        XCTAssertEqual(PixelRules.name(.screen), "Reduce screen wakes")
        XCTAssertEqual(PixelRules.name(.media), "Mute media")
        XCTAssertTrue(PixelRules.scope(.silent).contains("Call audio and alarms stay unchanged"))
        XCTAssertTrue(PixelRules.scope(.screen).contains("15 s"))
        XCTAssertTrue(PixelRules.scope(.screen).contains("Calls may still light the screen"))
        XCTAssertEqual(PixelRules.actualLine(.applied).text, "On the Pixel")
        XCTAssertEqual(PixelRules.actualLine(.changed).tone, .warn)
        XCTAssertEqual(PixelRules.actualLine(.needsConsent).text, "Needs your OK on the Pixel")
        XCTAssertTrue(PixelRules.consentText.contains("Link Gateway › Recovery"))

        let example = try XCTUnwrap(try PixelJSON.decode(PixelJSON.status()).managed)
        XCTAssertTrue(PixelRules.offersReapply(example, pixelFresh: true))
        XCTAssertFalse(PixelRules.needsConsent(example))
        XCTAssertEqual(PixelRules.summary(example, pixelFresh: true).text, "Changed on the Pixel")
        XCTAssertTrue(PixelRules.summary(example, pixelFresh: true).attention)
        let applied = try XCTUnwrap(try PixelJSON.decode(PixelJSON.status(PixelJSON.management())).managed)
        XCTAssertFalse(PixelRules.offersReapply(applied, pixelFresh: true))
        XCTAssertEqual(PixelRules.summary(applied, pixelFresh: true).text, "Silenced · Fewer screen wakes")
        XCTAssertFalse(PixelRules.summary(applied, pixelFresh: true).attention)
        XCTAssertEqual(PixelRules.summary(PixelManagement(revision: PixelJSON.revision), pixelFresh: true).text, "Not reported")
        let consent = try XCTUnwrap(try PixelJSON.decode(PixelJSON.status(PixelJSON.management(screen: false, states: ("off", "off", "off"), consent: false))).managed)
        XCTAssertTrue(PixelRules.needsConsent(consent))
        XCTAssertFalse(PixelRules.offersReapply(consent, pixelFresh: true))
        XCTAssertEqual(PixelRules.summary(consent, pixelFresh: true).text, "Needs your OK on the Pixel")
        let unavailable = try XCTUnwrap(try PixelJSON.decode(PixelJSON.status(PixelJSON.management(media: true, states: ("applied", "applied", "unavailable")))).managed)
        let failedRestore = unavailable.setting(.media, false)
        XCTAssertTrue(PixelRules.summary(failedRestore, pixelFresh: true).attention)
        XCTAssertTrue(PixelRules.offersReapply(failedRestore, pixelFresh: true))
        XCTAssertFalse(PixelRules.offersReapply(failedRestore, pixelFresh: false))
        XCTAssertTrue(PixelRules.offersReapply(unavailable, pixelFresh: true))
        XCTAssertEqual(PixelRules.summary(unavailable, pixelFresh: true).text, "Gateway couldn’t verify the change")
    }

    func testTheHealthRows() throws {
        let zone = try XCTUnwrap(TimeZone(identifier: "Europe/Amsterdam"))
        let now = date("2033-05-18T03:33:20Z")
        let g = try PixelJSON.decode(PixelJSON.status())
        XCTAssertEqual(PixelRules.lastReport(g, sinceAnswer: 3, serverNow: now, timeZone: zone), StatusRules.Row("Last report", "Just now", .good))
        XCTAssertEqual(PixelRules.lastReport(g, sinceAnswer: 12, serverNow: now, timeZone: zone).value, "16 s ago")
        XCTAssertTrue(PixelRules.fresh(g, sinceAnswer: 25))
        XCTAssertFalse(PixelRules.fresh(g, sinceAnswer: 26))
        XCTAssertEqual(PixelRules.lastReport(g, sinceAnswer: 26, serverNow: now, timeZone: zone).tone, .warn)
        let offline = try PixelJSON.decode(PixelJSON.status(fresh: false))
        XCTAssertEqual(
            PixelRules.lastReport(offline, sinceAnswer: 0, serverNow: date("2033-05-18T03:40:20Z"), timeZone: zone),
            StatusRules.Row("Last report", "Offline · last seen 05:33 · 7 min ago", .bad)
        )

        let r = try XCTUnwrap(g.managed?.report)
        XCTAssertEqual(PixelRules.health(r).map(\.value), [
            "Available", "Unlocked since it started", "To enable, open Link Gateway › Recovery › Allow spam labels", "Off", "Off", "1 min 30 s · 3 wakes",
            "OK · 26.4 °C",
        ])
        XCTAssertEqual(PixelRules.tone(PixelRules.health(r)), .good)
        var bad = r
        bad.root = false
        bad.unlocked = false
        bad.spam = true
        bad.standby = true
        bad.display = "doze"
        bad.screenOnS = 4_520
        bad.wakes = 1
        bad.power = "hot"
        bad.tempDeciC = nil
        XCTAssertEqual(PixelRules.health(bad).map(\.value), [
            "Unavailable for device settings", "Unlock the Pixel once to resume texts", "Allowed",
            "On · Gateway stays awake with the screen off", "Always-on display", "1 h 15 min · 1 wake",
            "Hot",
        ])
        XCTAssertEqual(PixelRules.tone(PixelRules.health(bad)), .warn)
        bad.power = "unplugged"
        XCTAssertEqual(PixelRules.tone(PixelRules.health(bad)), .bad)
        bad.power = "draining"
        XCTAssertEqual(PixelRules.power(bad), StatusRules.Row("Power", "Draining faster than it charges", .warn))
        XCTAssertEqual(PixelRules.tone([StatusRules.Row("A", "b")]), .none)
    }

    func testDurations() {
        XCTAssertEqual(PixelRules.duration(0), "0 s")
        XCTAssertEqual(PixelRules.duration(45), "45 s")
        XCTAssertEqual(PixelRules.duration(60), "1 min")
        XCTAssertEqual(PixelRules.duration(90), "1 min 30 s")
        XCTAssertEqual(PixelRules.duration(3_600), "1 h")
        XCTAssertEqual(PixelRules.duration(7_500), "2 h 5 min")
        XCTAssertEqual(PixelRules.duration(-5), "0 s")
    }
}

@MainActor
final class PixelModelTests: XCTestCase {
    private func answerStatus(_ r: ModelRig, _ json: String = PixelJSON.status(), method: String = "GET") {
        r.transport.answer("\(method) /v1/gateway", body: json, headers: ["Date": "Wed, 18 May 2033 03:33:20 GMT"])
    }

    private func loaded(_ json: String = PixelJSON.status()) async -> ModelRig {
        let r = ModelRig(enrolled: true)
        answerStatus(r, json)
        await r.model.pixel.reload()
        return r
    }

    /// The PATCHes sent, as raw JSON.
    private func patches(_ r: ModelRig) -> [String] {
        r.transport.requests.filter { $0.method == "PATCH" && $0.url.path == "/v1/gateway" }.map { String(decoding: $0.body ?? Data(), as: UTF8.self) }
    }

    private func advance(_ r: ModelRig, _ seconds: TimeInterval) async {
        let end = r.clock.now.addingTimeInterval(seconds)
        await r.settle()
        while r.clock.fireNext(until: end) { await r.settle() }
        r.clock.now = end
        await r.settle()
    }

    func testLoadsThisPixel() async {
        let r = ModelRig(enrolled: true)
        let p = r.model.pixel
        XCTAssertFalse(p.available, "hidden until Link answers")
        answerStatus(r)
        p.settingsShown()
        await r.settle()
        XCTAssertTrue(p.available)
        XCTAssertEqual(p.management?.revision, PixelJSON.revision)
        XCTAssertEqual(p.shown?.silent, true)
        XCTAssertTrue(p.pixelFresh)
        XCTAssertFalse(p.stale(at: r.clock.now))
        XCTAssertTrue(p.stale(at: r.clock.now.addingTimeInterval(PixelRules.staleSeconds + 1)))
        XCTAssertEqual(r.paths(), ["GET /v1/gateway"])
    }

    /// No row: a Link without `management`, no paired Pixel, an older Link (404).
    func testHiddenWithoutSomethingToManage() async {
        let r = await loaded(PixelJSON.status(nil))
        XCTAssertFalse(r.model.pixel.available, "a Link from before This Pixel")
        answerStatus(r, #"{"state":"empty","switches":{"calls":false,"sms":false},"selected":{"calls":true,"sms":true},"calls":"off","sms":"off"}"#)
        await r.model.pixel.reload()
        XCTAssertFalse(r.model.pixel.available)
        answerStatus(r)
        await r.model.pixel.reload()
        XCTAssertTrue(r.model.pixel.available)
        r.transport.answer("GET /v1/gateway", status: 404, body: #"{"error":{"code":"not_found","message":"x"}}"#)
        await r.model.pixel.reload()
        XCTAssertFalse(r.model.pixel.available)
        XCTAssertTrue(r.model.pixel.notFound)
        XCTAssertNotNil(r.model.pixel.change(.set(.media, true)), "nothing to change")
        XCTAssertEqual(patches(r), [])
    }

    /// A switch sends only its field with the revision shown, shows at once, and takes Link's answer.
    func testAChangeSendsOneFieldAndShowsAtOnce() async {
        let r = await loaded()
        let p = r.model.pixel
        let gate = Gate()
        r.transport.hold("PATCH /v1/gateway", until: gate)
        answerStatus(r, PixelJSON.status(PixelJSON.management(revision: "1111111111111111", media: true, reportRevision: PixelJSON.revision)), method: "PATCH")
        XCTAssertNil(p.change(.set(.media, true)))
        for _ in 0..<20 { await Task.yield() }
        XCTAssertTrue(p.saving)
        XCTAssertEqual(p.shown?.media, true, "shown at once")
        XCTAssertEqual(p.management?.media, false, "Link's own still")
        XCTAssertNil(p.change(.set(.silent, false)), "ignored while one is on its way")
        gate.release()
        await r.settle()
        XCTAssertFalse(p.saving)
        XCTAssertNil(p.error)
        XCTAssertEqual(patches(r), [#"{"management":{"media":true,"revision":"0123456789abcdef"}}"#])
        XCTAssertEqual(p.management?.revision, "1111111111111111")
        XCTAssertEqual(p.management?.media, true)
        // The Pixel still reports the revision before: waiting for it.
        XCTAssertEqual(PixelRules.actual(.media, p.management!, pixelFresh: true), .pending)
        XCTAssertTrue(r.logs.all.contains("pixel management saved media=true"))
        // The same again sends nothing.
        XCTAssertNil(p.change(.set(.media, true)))
        await r.settle()
        XCTAssertEqual(patches(r).count, 1)
    }

    /// Apply again and Restore previous settings.
    func testApplyAgainAndRestore() async {
        let r = await loaded()
        let p = r.model.pixel
        answerStatus(r, method: "PATCH")
        p.change(.reapply)
        await r.settle()
        answerStatus(r, PixelJSON.status(PixelJSON.management(revision: "2222222222222222", silent: false, screen: false)), method: "PATCH")
        p.change(.restore)
        await r.settle()
        XCTAssertEqual(patches(r), [
            #"{"management":{"reapply":true,"revision":"0123456789abcdef"}}"#,
            #"{"management":{"media":false,"revision":"0123456789abcdef","screen":false,"silent":false}}"#,
        ])
        XCTAssertEqual(p.management?.anyOn, false)
        XCTAssertNil(p.change(.restore), "nothing on: nothing to send")
        await r.settle()
        XCTAssertEqual(patches(r).count, 2)
    }

    /// Changed on another phone meanwhile: read again, and the change isn't sent again.
    func testAConflictReadsAgainWithoutResending() async {
        let r = await loaded()
        let p = r.model.pixel
        r.transport.answer("PATCH /v1/gateway", status: 409, body: #"{"error":{"code":"settings_changed","message":"x"}}"#)
        answerStatus(r, PixelJSON.status(PixelJSON.management(revision: "3333333333333333", silent: false)))
        XCTAssertNil(p.change(.set(.screen, false)))
        await r.settle()
        XCTAssertEqual(patches(r).count, 1, "not sent again")
        XCTAssertEqual(p.error, PixelModel.changedElsewhere)
        XCTAssertEqual(p.management?.revision, "3333333333333333")
        XCTAssertEqual(p.shown?.screen, true, "what Link has now")
        XCTAssertFalse(p.saving)
        XCTAssertEqual(r.paths(), ["GET /v1/gateway", "PATCH /v1/gateway", "GET /v1/gateway"])

        // Removed on another phone: read again; nothing left to manage.
        r.transport.answer("PATCH /v1/gateway", status: 409, body: #"{"error":{"code":"gateway_not_paired","message":"x"}}"#)
        answerStatus(r, #"{"state":"empty","switches":{"calls":false,"sms":false},"selected":{"calls":true,"sms":true},"calls":"off","sms":"off"}"#)
        p.change(.set(.media, true))
        await r.settle()
        XCTAssertEqual(p.error, PixelModel.notPaired)
        XCTAssertFalse(p.available)
    }

    func testRefusedChanges() async {
        let r = await loaded()
        let p = r.model.pixel
        r.transport.answer("PATCH /v1/gateway", status: 503, body: #"{"error":{"code":"gateway_unavailable","message":"x"}}"#)
        p.change(.set(.media, true))
        await r.settle()
        XCTAssertEqual(p.error, PixelModel.serverProblem)
        XCTAssertEqual(p.shown?.media, false, "back to Link's")
        r.transport.answer("PATCH /v1/gateway", status: 422, body: #"{"error":{"code":"invalid_field","message":"x","field":"management.revision"}}"#)
        p.change(.set(.media, true))
        await r.settle()
        XCTAssertEqual(p.error, PixelModel.changeRefused)
        XCTAssertTrue(r.logs.all.contains("pixel management change refused status=422 code=invalid_field field=management.revision"))
        r.transport.fail("PATCH /v1/gateway", TransportError.unreachable("offline"))
        p.change(.set(.media, true))
        await r.settle()
        XCTAssertEqual(p.error, PixelModel.unreachable)
        r.transport.answer("PATCH /v1/gateway", status: 403, body: #"{"error":{"code":"device_disabled","message":"x"}}"#)
        p.change(.set(.media, true))
        await r.settle()
        XCTAssertEqual(p.error, PixelModel.paused)
        XCTAssertTrue(p.paused)
        // An older Link answering the change 404 hides This Pixel.
        answerStatus(r)
        await p.reload()
        r.transport.answer("PATCH /v1/gateway", status: 404, body: #"{"error":{"code":"not_found","message":"x"}}"#)
        p.change(.set(.media, true))
        await r.settle()
        XCTAssertTrue(p.notFound)
        XCTAssertFalse(p.available)
        // The requests never carry the route switches.
        for body in patches(r) {
            XCTAssertFalse(body.contains("calls") || body.contains("sms"), body)
        }
    }

    /// Every 5 s while This Pixel is in front, and never otherwise.
    func testReadsEveryFiveSecondsOnlyWhileInFront() async {
        let r = ModelRig(enrolled: true)
        let p = r.model.pixel
        for _ in 0..<4 { answerStatus(r) }
        p.setScreenVisible(true)
        await advance(r, 0)
        XCTAssertEqual(r.paths(), ["GET /v1/gateway"])
        await advance(r, 5)
        await advance(r, 5)
        XCTAssertEqual(r.paths().count, 3)
        p.setScreenVisible(false)
        await advance(r, 60)
        XCTAssertEqual(r.paths().count, 3, "nothing while hidden")
        XCTAssertEqual(r.clock.pending, 0)
    }

    /// A read that went out before a change's answer doesn't put the older choices back.
    func testALateReadDoesNotUndoAChange() async {
        let r = await loaded()
        let p = r.model.pixel
        let gate = Gate()
        r.transport.hold("GET /v1/gateway", until: gate)
        answerStatus(r)
        p.settingsShown()
        // Make sure the stale GET is actually in flight before starting the save.
        // A fixed number of yields does not guarantee either task has run.
        let readDeadline = ContinuousClock.now + .seconds(5)
        while r.paths().count < 2 && ContinuousClock.now < readDeadline { await Task.yield() }
        XCTAssertEqual(r.paths(), ["GET /v1/gateway", "GET /v1/gateway"])
        answerStatus(r, PixelJSON.status(PixelJSON.management(revision: "4444444444444444", media: true)), method: "PATCH")
        XCTAssertNil(p.change(.set(.media, true)))
        let saveDeadline = ContinuousClock.now + .seconds(5)
        while p.saving && ContinuousClock.now < saveDeadline { await Task.yield() }
        XCTAssertFalse(p.saving)
        XCTAssertEqual(p.management?.revision, "4444444444444444")
        gate.release()
        await r.settle()
        XCTAssertEqual(p.management?.revision, "4444444444444444", "the read from before stays dropped")
        XCTAssertEqual(p.management?.media, true)
    }

    /// A `gateway.changed` notice reads again once something was read; sign-out forgets it all.
    func testANoticeReadsAgainAndSignOutForgets() async {
        let r = ModelRig(enrolled: true)
        r.model.pixel.changed()
        await r.settle()
        XCTAssertEqual(r.paths(), [], "nothing read yet, nothing on screen")
        answerStatus(r)
        await r.model.pixel.reload()
        answerStatus(r, PixelJSON.status(PixelJSON.management(revision: "5555555555555555")))
        _ = await r.model.alertArrived(.gateway(change: .unknown))
        await r.settle()
        XCTAssertEqual(r.model.pixel.management?.revision, "5555555555555555")
        r.model.pixel.clear()
        XCTAssertNil(r.model.pixel.status)
        XCTAssertFalse(r.model.pixel.available)
    }

    /// Link's last answer goes faded when Link stops answering, and comes back.
    func testUnreachableKeepsTheLastAnswer() async {
        let r = await loaded()
        let p = r.model.pixel
        r.transport.fail("GET /v1/gateway", TransportError.unreachable("offline"))
        await p.reload()
        XCTAssertTrue(p.unreachable)
        XCTAssertTrue(p.available, "the last answer stays")
        XCTAssertTrue(p.stale(at: r.clock.now))
        answerStatus(r)
        await p.reload()
        XCTAssertFalse(p.unreachable)
        r.transport.answer("GET /v1/gateway", status: 403, body: #"{"error":{"code":"device_disabled","message":"x"}}"#)
        await p.reload()
        XCTAssertTrue(p.paused)
        XCTAssertTrue(p.stale(at: r.clock.now))
    }
}
