import Foundation
import XCTest
@testable import LinkKit

/// WhatsApp's edges on this phone (design B, second pass): the outbox must hold a send before
/// it goes, only answers that prove nothing went make a send "Not sent", first sends by number
/// stay in sight, a session that ends leaves nothing behind, and keeping up while a chat is on
/// screen. Every answer comes from the shared fixtures or made-up values.
extension WhatsAppModelTests {
    static let newNumber = "+31645678901"
    static let notFound = #"{"error":{"code":"not_found","message":"x"}}"#
    static var utc: SMSCalendar { SMSCalendar(timeZone: TimeZone(identifier: "UTC")!, today: date("2026-12-19T12:00:00Z")) }

    func entry(_ key: String = WhatsAppModelTests.key1, startedAt: Date, account: String? = "2026-12-18T20:15:00Z", to: String? = nil) -> WhatsAppOutboxEntry {
        WhatsAppOutboxEntry(
            key: key, chatId: to == nil ? Self.milo : nil, to: to, text: "Sending it now", startedAt: startedAt, account: account,
            deviceId: ModelRig.credentials.deviceId
        )
    }

    /// A model of its own on the rig's server, for an outbox the rig can't set up before launch.
    func standalone(_ r: ModelRig, _ outbox: WhatsAppOutbox) -> WhatsAppModel {
        let wa = WhatsAppModel(outbox: outbox, now: { r.clock.now })
        wa.api = r.model.whatsapp.api
        wa.selfDeviceId = r.model.whatsapp.selfDeviceId
        wa.wait = { _ in }
        return wa
    }

    func statusEvent(_ json: String) throws -> WhatsAppEvent {
        WhatsAppEvent(kind: "status", status: try LinkJSON.decode(WhatsAppStatus.self, from: Data(json.utf8)))
    }

    /// The changes feed with these chats and messages.
    func feed(chats: [WhatsAppChat] = [], messages: [WhatsAppMessage] = [], removedMessages: [String] = []) throws -> String {
        var c = try LinkJSON.decode(WhatsAppChanges.self, from: Data(Self.changes(removedMessages: removedMessages).utf8))
        c.chats = chats
        c.messages = messages
        return String(decoding: try LinkJSON.encode(c), as: UTF8.self)
    }

    func fixtureChats() throws -> [WhatsAppChat] {
        try LinkJSON.decode(WhatsAppChatsResponse.self, from: Repo.fixture("whatsapp_chats_response.json")).chats
    }

    func annaPage() throws -> WhatsAppMessagesResponse {
        try LinkJSON.decode(WhatsAppMessagesResponse.self, from: Repo.fixture("whatsapp_messages_response.json"))
    }

    func chatJSON(_ chat: WhatsAppChat) throws -> String {
        #"{"chat":\#(String(decoding: try LinkJSON.encode(chat), as: UTF8.self))}"#
    }

    func push(_ chatId: String) -> WhatsAppAlertPush {
        WhatsAppAlertPush(chatId: chatId, expiresAt: date("2026-12-19T10:00:00Z"), sentAt: date("2026-12-19T09:50:00Z"))
    }

    func yields(_ n: Int = 200) async {
        for _ in 0..<n { await Task.yield() }
    }

    // MARK: The outbox comes first

    func testASendTheOutboxCantKeepIsNotSentAndKeepsItsDraft() async throws {
        let r = rig()
        await linked(r)
        let wa = r.model.whatsapp
        r.outbox.failSaves = true
        wa.setDraft("On my way", for: Self.anna)
        XCTAssertEqual(wa.send(chatId: Self.anna), .problem(WhatsAppText.notKept))
        r.transport.answer("POST /v1/whatsapp/lookup", body: #"{"on_whatsapp":true}"#)
        wa.lookUpNumber(Self.newNumber)
        await r.settle()
        XCTAssertEqual(wa.send(to: Self.newNumber, text: "Hello"), .problem(WhatsAppText.notKept))
        await r.settle()
        XCTAssertEqual(wa.draft(Self.anna), "On my way", "the text stays")
        XCTAssertTrue(wa.pending.isEmpty)
        XCTAssertEqual(count(r, "POST /v1/whatsapp/messages"), 0, "nothing goes that the phone doesn't hold")

        r.outbox.failSaves = false
        r.transport.answer("POST /v1/whatsapp/messages", status: 202, fixture: "whatsapp_send_response_queued.json")
        guard case .started(let key) = wa.send(chatId: Self.anna) else { return XCTFail("held now: it goes") }
        XCTAssertEqual(r.outbox.held.map(\.key), [key])
        XCTAssertEqual(wa.draft(Self.anna), "")
        await r.settle()
        XCTAssertEqual(count(r, "POST /v1/whatsapp/messages"), 1)
    }

    func testAnOutboxThatCantBeReadYetIsLeftAloneAndHoldsBackNewSends() async throws {
        let r = rig()
        let held = entry(startedAt: r.clock.now.addingTimeInterval(-60))
        let box = MemoryWhatsAppOutbox([held])
        box.unreadable = true
        let wa = standalone(r, box)
        wa.reloadOutbox()
        XCTAssertFalse(wa.outboxReady)
        XCTAssertTrue(wa.pending.isEmpty)
        r.transport.answer("GET /v1/whatsapp/status", fixture: "whatsapp_status.json")
        r.transport.answer("GET /v1/whatsapp/chats", fixture: "whatsapp_chats_response.json")
        r.transport.answer("GET /v1/whatsapp/changes", body: Self.changes())
        await wa.refresh()
        await wa.settle()
        wa.setDraft("Dinner?", for: Self.anna)
        XCTAssertEqual(wa.send(chatId: Self.anna), .problem(WhatsAppText.notKept))
        XCTAssertEqual(wa.draft(Self.anna), "Dinner?")
        XCTAssertEqual(box.held, [held], "never erased or written over")
        XCTAssertEqual(box.saves, 0)

        // The first unlock: it reads. The send in doubt is back (never sent again); new ones go.
        box.unreadable = false
        r.transport.answer("POST /v1/whatsapp/messages", status: 202, fixture: "whatsapp_send_response_queued.json")
        guard case .started(let key) = wa.send(chatId: Self.anna) else { return XCTFail("readable: it goes") }
        XCTAssertEqual(Set(box.held.map(\.key)), [Self.key1, key])
        XCTAssertEqual(wa.pending.first { $0.key == Self.key1 }?.state, .unsure)
        await wa.settle()
        let posts = r.transport.requests.filter { $0.method == "POST" && $0.url.path == "/v1/whatsapp/messages" }
        XCTAssertEqual(posts.map { $0.headers["Idempotency-Key"] }, [key], "the held send isn't sent again")
    }

    func testAnotherAccountWhileTheOutboxCantBeReadLeavesTheFile() async throws {
        let r = rig()
        let held = entry(startedAt: r.clock.now.addingTimeInterval(-60))
        let box = MemoryWhatsAppOutbox([held])
        box.unreadable = true
        let wa = standalone(r, box)
        r.transport.answer("GET /v1/whatsapp/status", fixture: "whatsapp_status.json")
        r.transport.answer("GET /v1/whatsapp/chats", fixture: "whatsapp_chats_response.json")
        r.transport.answer("GET /v1/whatsapp/changes", body: Self.changes())
        await wa.refresh()
        await wa.settle()
        r.transport.answer("GET /v1/whatsapp/chats", fixture: "whatsapp_chats_response.json")
        r.transport.answer("GET /v1/whatsapp/changes", body: Self.changes())
        wa.apply(try statusEvent(Self.status("connected", linkedAt: "2026-12-19T11:00:00Z")))
        await wa.settle()
        XCTAssertEqual(box.held, [held], "not erased while it can't be read")
        box.unreadable = false
        wa.reloadOutbox()
        XCTAssertTrue(wa.outboxReady)
        XCTAssertTrue(wa.pending.isEmpty, "a send of the earlier link: Link can't answer for it now")
    }

    // MARK: Which answers prove a send didn't go

    func testOnlyAnswersThatProveNothingWentMakeASendNotSent() {
        let proof: [(Int, String)] = [
            (409, "whatsapp_paused"), (409, "whatsapp_cannot_send"), (409, "whatsapp_send_abandoned"), (422, "whatsapp_not_on_whatsapp"),
            (422, "invalid_field"), (400, "bad_request"), (400, "idempotency_key_required"), (413, "payload_too_large"), (429, "rate_limited"),
            (404, "not_found"), (0, "invalid_idempotency_key"),
        ]
        for (status, code) in proof {
            XCTAssertTrue(WhatsAppText.provesNotSent(APIError(httpStatus: status, code: code)), "\(status) \(code)")
        }
        let doubt: [(Int, String)] = [
            (410, "whatsapp_resync_required"), (409, "whatsapp_not_linked"), (408, "http_408"), (422, "idempotency_key_reused"),
            (403, "home_lan_only"), (403, "device_disabled"), (500, "internal"), (502, "http_502"), (503, "whatsapp_unavailable"),
            (404, "http_404"), (409, "something_new"), (418, "whatsapp_paused"),
        ]
        for (status, code) in doubt {
            XCTAssertFalse(WhatsAppText.provesNotSent(APIError(httpStatus: status, code: code)), "\(status) \(code)")
        }
    }

    func testAnswersThatProveNothingLeaveTheSendInDoubtAndSendNothingMore() async throws {
        let cases: [(Int, String)] = [
            (410, #"{"error":{"code":"whatsapp_resync_required","message":"x"}}"#), (408, ""),
            (422, #"{"error":{"code":"idempotency_key_reused","message":"x"}}"#), (409, #"{"error":{"code":"whatsapp_not_linked","message":"x"}}"#),
            (502, "<html>bad gateway</html>"),
        ]
        for (status, body) in cases {
            let r = rig()
            await linked(r)
            let wa = r.model.whatsapp
            wa.setDraft("Hi", for: Self.anna)
            r.transport.answer("POST /v1/whatsapp/messages", status: status, body: body)
            r.transport.answer("GET /v1/whatsapp/status", fixture: "whatsapp_status.json")
            r.transport.answer("GET /v1/whatsapp/changes", body: Self.changes())
            wa.send(chatId: Self.anna)
            await r.settle()
            XCTAssertEqual(wa.pending.first?.state, .unsure, "\(status)")
            XCTAssertEqual(r.outbox.held.count, 1, "kept (\(status))")
            XCTAssertEqual(count(r, "POST /v1/whatsapp/messages"), 1, "sent once (\(status))")
            wa.perform(.sendAgain, on: try XCTUnwrap(wa.pending.first?.id))
            await r.settle()
            XCTAssertEqual(count(r, "POST /v1/whatsapp/messages"), 1, "in doubt: no Send again (\(status))")
        }
    }

    func testLogLinesNameOnlyTheContractsCodes() async throws {
        XCTAssertEqual(WhatsAppText.logCode(APIError(httpStatus: 409, code: "whatsapp_paused")), "whatsapp_paused")
        XCTAssertEqual(WhatsAppText.logCode(APIError(httpStatus: 502, code: "upstream +31612345678")), "http_502")
        let r = rig()
        await linked(r)
        let wa = r.model.whatsapp
        wa.setDraft("Hi", for: Self.anna)
        r.transport.answer("POST /v1/whatsapp/messages", status: 500, body: #"{"error":{"code":"bridge_+31612345678","message":"x"}}"#)
        wa.send(chatId: Self.anna)
        await r.settle()
        XCTAssertFalse(r.logs.all.joined(separator: "\n").contains("31612345678"))
        XCTAssertTrue(r.logs.all.contains { $0.contains("code=http_500") })
    }

    // MARK: Checking a send in doubt

    func testA404IsNoFenceUnlessLinksStatusWasReadAndItIsLinksOwnAnswer() async throws {
        let r = rig()
        await linked(r)
        let wa = r.model.whatsapp
        wa.setDraft("Hi", for: Self.anna)
        r.transport.fail("POST /v1/whatsapp/messages", TransportError.unreachable("x"))
        wa.send(chatId: Self.anna)
        await r.settle()
        let p = try XCTUnwrap(wa.pending.first)

        // The status couldn't be read since: Link's account isn't confirmed.
        r.transport.fail("GET /v1/whatsapp/status", TransportError.unreachable("x"))
        await wa.reloadStatus()
        XCTAssertTrue(wa.unreachable)
        r.transport.answer("GET /v1/whatsapp/sends/\(p.key)", status: 404, body: Self.notFound)
        wa.perform(.checkNow, on: p.id)
        await r.settle()
        XCTAssertEqual(wa.pending.first?.state, .unsure, "unconfirmed: no proof")

        // Confirmed, but a 404 that isn't Link's own error.
        r.transport.answer("GET /v1/whatsapp/status", fixture: "whatsapp_status.json")
        await wa.reloadStatus()
        r.transport.answer("GET /v1/whatsapp/sends/\(p.key)", status: 404, body: "<html>not here</html>")
        wa.perform(.checkNow, on: p.id)
        await r.settle()
        XCTAssertEqual(wa.pending.first?.state, .unsure, "not Link's answer: no proof")

        // Link's own 404, the account and this phone confirmed: the fence.
        r.transport.answer("GET /v1/whatsapp/sends/\(p.key)", status: 404, body: Self.notFound)
        r.transport.answer("GET /v1/whatsapp/status", fixture: "whatsapp_status.json")
        wa.perform(.checkNow, on: p.id)
        await r.settle()
        guard case .notSent = wa.pending.first?.state else { return XCTFail("fenced") }
        XCTAssertEqual(count(r, "POST /v1/whatsapp/messages"), 1)
    }

    func testA410ForASendsKeyIsNoProofEither() async throws {
        let r = rig()
        await linked(r)
        let wa = r.model.whatsapp
        wa.setDraft("Hi", for: Self.anna)
        r.transport.fail("POST /v1/whatsapp/messages", TransportError.unreachable("x"))
        wa.send(chatId: Self.anna)
        await r.settle()
        let p = try XCTUnwrap(wa.pending.first)
        r.transport.answer("GET /v1/whatsapp/sends/\(p.key)", status: 410, body: #"{"error":{"code":"whatsapp_resync_required","message":"x"}}"#)
        r.transport.answer("GET /v1/whatsapp/changes", body: Self.changes())
        wa.perform(.checkNow, on: p.id)
        await r.settle()
        XCTAssertEqual(wa.pending.first?.state, .unsure)
        XCTAssertEqual(wa.pending.first?.note, WhatsAppText.goneFromLink)
        XCTAssertEqual(r.outbox.held.map(\.key), [p.key])
    }

    func testASendTooOldToCheckIsNeverAskedAboutAndOnlyDiscarded() async throws {
        let r = rig(outbox: [entry(startedAt: date("2026-12-04T09:00:00Z"))])
        let wa = r.model.whatsapp
        XCTAssertEqual(wa.pending.first?.expired, true)
        XCTAssertEqual(wa.pending.first?.note, WhatsAppText.tooOldToCheck)
        await linked(r)
        let id = WhatsAppText.pendingPrefix + Self.key1
        var bubble: WhatsAppBubble?
        for item in wa.thread(Self.milo, names: .none, calendar: Self.utc) {
            if case .bubble(let b) = item, b.id == id { bubble = b }
        }
        XCTAssertEqual(bubble?.actions, [.discard], "too old: no Check now, never Send again")
        wa.perform(.checkNow, on: id)
        await r.settle()
        XCTAssertFalse(r.paths().contains { $0.hasPrefix("GET /v1/whatsapp/sends/") }, "an expired key is never asked about")
        XCTAssertEqual(r.outbox.held.map(\.key), [Self.key1], "kept until the person discards it")
        wa.perform(.discard, on: id)
        XCTAssertTrue(wa.pending.isEmpty)
        XCTAssertTrue(r.outbox.held.isEmpty)
        XCTAssertFalse(r.paths().contains("POST /v1/whatsapp/messages"))
    }

    func testASendThatGetsTooOldWhileHeldStopsBeingAskedAbout() async throws {
        let r = rig()
        await linked(r)
        let wa = r.model.whatsapp
        wa.setDraft("Hi", for: Self.anna)
        r.transport.fail("POST /v1/whatsapp/messages", TransportError.unreachable("x"))
        wa.send(chatId: Self.anna)
        await r.settle()
        r.clock.now = r.clock.now.addingTimeInterval(WhatsAppText.keyLifetime)
        wa.checkUnsure()
        await r.settle()
        XCTAssertEqual(wa.pending.first?.expired, true)
        XCTAssertFalse(r.paths().contains { $0.hasPrefix("GET /v1/whatsapp/sends/") })
    }

    func testASendOfAnEarlierLinkIsDroppedOnceTheStatusIsRead() async throws {
        let r = rig(outbox: [entry(startedAt: date("2026-12-10T20:00:00Z"), account: "2026-12-01T08:00:00Z")])
        XCTAssertEqual(r.model.whatsapp.pending.count, 1)
        await linked(r)
        XCTAssertTrue(r.model.whatsapp.pending.isEmpty)
        XCTAssertTrue(r.outbox.held.isEmpty)
        XCTAssertFalse(r.paths().contains { $0.hasPrefix("GET /v1/whatsapp/sends/") })
    }

    // MARK: First sends by number

    func testASendByNumberWaitsForLinksYesAndNeverTakesAnotherPersonsChat() async throws {
        let r = rig()
        await linked(r)
        let wa = r.model.whatsapp
        let all = try fixtureChats()
        let group = try XCTUnwrap(all.first { $0.chatId == Self.texel })
        let anna = try XCTUnwrap(all.first { $0.chatId == Self.anna })
        r.transport.answer("POST /v1/whatsapp/lookup", body: #"{"on_whatsapp":true,"chat":\#(String(decoding: try LinkJSON.encode(group), as: UTF8.self))}"#)
        XCTAssertEqual(wa.send(to: "06 4567 8901", text: "Hello"), .unavailable(WhatsAppText.checkFirst))
        await r.settle()
        XCTAssertEqual(count(r, "POST /v1/whatsapp/lookup"), 1, "asked, not sent")
        XCTAssertEqual(count(r, "POST /v1/whatsapp/messages"), 0)
        XCTAssertEqual(wa.lookup(Self.newNumber), .onWhatsApp(chatId: nil), "a group is never the person's chat")

        r.transport.answer("POST /v1/whatsapp/lookup", body: #"{"on_whatsapp":true,"chat":\#(String(decoding: try LinkJSON.encode(anna), as: UTF8.self))}"#)
        wa.lookUpNumber("+31656789012")
        await r.settle()
        XCTAssertEqual(wa.lookup("+31656789012"), .onWhatsApp(chatId: nil), "another number's chat isn't this one's")

        r.transport.answer("POST /v1/whatsapp/messages", status: 202, fixture: "whatsapp_send_response_queued.json")
        guard case .started = wa.send(to: "06 4567 8901", text: "Hello") else { return XCTFail("Link said yes: it goes") }
        await r.settle()
        let post = try XCTUnwrap(r.transport.requests.last { $0.method == "POST" && $0.url.path == "/v1/whatsapp/messages" })
        XCTAssertEqual(try JSONSerialization.jsonObject(with: post.body ?? Data()) as? [String: String], ["to": Self.newNumber, "text": "Hello"])
        XCTAssertEqual(wa.startedChat, WhatsAppStartedChat(key: try XCTUnwrap(post.headers["Idempotency-Key"]), to: Self.newNumber, chatId: Self.anna))
    }

    func testAFirstSendByNumberHasItsOwnRowAndIsStillThereAfterARelaunch() async throws {
        let r = rig()
        await linked(r)
        let wa = r.model.whatsapp
        r.transport.answer("POST /v1/whatsapp/lookup", body: #"{"on_whatsapp":true}"#)
        wa.lookUpNumber(Self.newNumber)
        await r.settle()
        r.transport.fail("POST /v1/whatsapp/messages", TransportError.unreachable("x"))
        guard case .started = wa.send(to: Self.newNumber, text: "Hello") else { return XCTFail("started") }
        await r.settle()
        let row = try XCTUnwrap(wa.rows(names: .none, calendar: Self.utc).first { $0.id == WhatsAppText.newChatPrefix + Self.newNumber })
        XCTAssertTrue(row.warn, "in doubt shows")
        XCTAssertEqual(row.preview, WhatsAppText.notSure)
        XCTAssertEqual(WhatsAppText.newChatNumber(row.chatId), Self.newNumber)
        XCTAssertEqual(wa.newSends(to: "06 4567 8901").map(\.state), [.unsure])

        // Relaunched: the row is there before Link answers, asked about once it does, never sent again.
        let again = rig(outbox: r.outbox.held)
        XCTAssertTrue(again.model.whatsapp.rows(names: .none, calendar: Self.utc).contains { $0.id == row.id })
        again.transport.answer("GET /v1/whatsapp/sends/", fixture: "whatsapp_send_response_queued.json")
        await linked(again)
        XCTAssertFalse(again.paths().contains("POST /v1/whatsapp/messages"))
        XCTAssertTrue(again.model.whatsapp.pending.isEmpty)
        XCTAssertEqual(again.model.whatsapp.startedChat?.to, Self.newNumber)
        XCTAssertEqual(again.model.whatsapp.startedChat?.chatId, Self.anna)
        XCTAssertFalse(again.model.whatsapp.rows(names: .none, calendar: Self.utc).contains { $0.id == row.id }, "answered: its chat has it")
    }

    // MARK: The session's edges

    func testTheSessionsEndFreesTheSettingsAndDropsTheirLateAnswer() async throws {
        let r = rig()
        await linked(r)
        let wa = r.model.whatsapp
        let gate = Gate()
        r.transport.hold("PATCH /v1/whatsapp/settings", until: gate)
        r.transport.answer("PATCH /v1/whatsapp/settings", body: Self.status("paused"))
        wa.setPaused(true)
        await yields()
        XCTAssertTrue(wa.busy)
        let session = wa.session
        r.transport.answer("GET /v1/whatsapp/chats", fixture: "whatsapp_chats_response.json")
        r.transport.answer("GET /v1/whatsapp/changes", body: Self.changes())
        r.model.whatsappChanged(try statusEvent(Self.status("connected", linkedAt: "2026-12-19T11:00:00Z")))
        XCTAssertNotEqual(wa.session, session, "the screens are told")
        XCTAssertFalse(wa.busy, "nothing on its way holds the screen")
        XCTAssertFalse(wa.unlocked, "the check comes again")
        gate.release()
        await r.settle()
        XCTAssertEqual(wa.connection, .connected(syncing: false), "the earlier session's answer is dropped")
        XCTAssertFalse(wa.busy)
    }

    func testLeavingSettingsWhileUnlinkIsOnItsWayLeavesNothingHanging() async throws {
        let r = rig()
        await linked(r)
        let wa = r.model.whatsapp
        wa.askUnlink()
        await r.settle()
        let gate = Gate()
        r.transport.hold("POST /v1/whatsapp/unlink", until: gate)
        r.transport.answer("POST /v1/whatsapp/unlink", status: 503, body: #"{"error":{"code":"whatsapp_unavailable","message":"x"}}"#)
        wa.confirmUnlink()
        XCTAssertTrue(wa.busy)
        wa.lock()
        XCTAssertFalse(wa.busy)
        XCTAssertFalse(wa.unlinkAsked)
        gate.release()
        await r.settle()
        XCTAssertNil(wa.error, "the screen is gone: its error doesn't come back")
        XCTAssertFalse(wa.busy)
    }

    func testAStatusReadOlderThanAnEventIsReadAgain() async throws {
        let r = rig()
        await linked(r)
        let wa = r.model.whatsapp
        let gate = Gate()
        r.transport.hold("GET /v1/whatsapp/status", until: gate)
        r.transport.answer("GET /v1/whatsapp/status", body: Self.status("connected"))
        r.transport.answer("GET /v1/whatsapp/status", body: Self.status("paused"))
        let read = Task { await wa.reloadStatus() }
        await yields()
        r.model.whatsappChanged(try statusEvent(Self.status("paused")))
        XCTAssertEqual(wa.connection, .paused)
        gate.release()
        await read.value
        await r.settle()
        XCTAssertEqual(wa.connection, .paused, "the older read doesn't win")
        XCTAssertEqual(count(r, "GET /v1/whatsapp/status"), 3, "read once more after the event")
    }

    func testSendLosingAccessHidesChatsAndRecoversOnlyByKey() async throws {
        for disabled in [true, false] {
            let r = rig()
            await linked(r)
            let wa = r.model.whatsapp
            wa.setDraft("Hi", for: Self.anna)
            if disabled {
                r.transport.answer("POST /v1/whatsapp/messages", status: 403, body: #"{"error":{"code":"device_disabled","message":"x"}}"#)
            } else {
                r.transport.fail("POST /v1/whatsapp/messages", TransportError.pinMismatch)
            }
            wa.send(chatId: Self.anna)
            await r.settle()
            let p = try XCTUnwrap(wa.pending.first)
            XCTAssertEqual(p.state, .unsure)
            XCTAssertTrue(wa.suspended)
            XCTAssertFalse(wa.shown)
            XCTAssertTrue(wa.chats.isEmpty)
            XCTAssertEqual(r.outbox.held.map(\.key), [p.key])
            r.transport.answer("GET /v1/whatsapp/sends/\(p.key)", fixture: "whatsapp_send_response_queued.json")
            await linked(r)
            XCTAssertTrue(wa.pending.isEmpty)
            XCTAssertEqual(count(r, "GET /v1/whatsapp/sends/\(p.key)"), 1)
            XCTAssertEqual(count(r, "POST /v1/whatsapp/messages"), 1)
        }
    }

    func testDisabledBeforePostCannotStartANetworkSend() async throws {
        let r = rig()
        await linked(r)
        let wa = r.model.whatsapp
        wa.setDraft("Hi", for: Self.anna)
        wa.send(chatId: Self.anna)
        wa.suspend()
        await r.settle()
        XCTAssertEqual(count(r, "POST /v1/whatsapp/messages"), 0)
        XCTAssertEqual(wa.pending.first?.state, .unsure)
    }

    func testLeavingSettingsBeforeOwnerPromptDropsTheRequest() async throws {
        let r = rig()
        await linked(r)
        let wa = r.model.whatsapp
        wa.setPaused(true)
        wa.askUnlink()
        wa.lock()
        await r.settle()
        XCTAssertFalse(wa.unlocked)
        XCTAssertFalse(wa.unlinkAsked)
        XCTAssertEqual(count(r, "PATCH /v1/whatsapp/settings"), 0)
    }

    func testAKey404WithNoLongerSupportedServerIsNoProof() async throws {
        let r = rig()
        await linked(r)
        let wa = r.model.whatsapp
        wa.setDraft("Hi", for: Self.anna)
        r.transport.fail("POST /v1/whatsapp/messages", TransportError.unreachable("no answer"))
        wa.send(chatId: Self.anna)
        await r.settle()
        let p = try XCTUnwrap(wa.pending.first)
        r.transport.answer("GET /v1/whatsapp/sends/\(p.key)", status: 404, body: Self.notFound)
        r.transport.answer("GET /v1/whatsapp/status", status: 404, body: Self.notFound)
        wa.perform(.checkNow, on: p.id)
        await r.settle()
        XCTAssertEqual(wa.pending.first?.state, .unsure)
        XCTAssertTrue(wa.absent)
        XCTAssertEqual(r.outbox.held.map(\.key), [p.key])
    }

    func testADisabledPhoneHidesWhatsAppAndItsAlertsUntilItIsEnabled() async throws {
        let r = rig()
        await linked(r)
        let wa = r.model.whatsapp
        wa.setDraft("private", for: Self.anna)
        var device = try LinkJSON.decode(DeviceView.self, from: Repo.fixture("device_view.json"))
        device.enabled = false
        r.model.deviceChanged(device)
        XCTAssertTrue(wa.suspended)
        XCTAssertFalse(wa.shown)
        XCTAssertTrue(wa.chats.isEmpty)
        XCTAssertEqual(wa.draft(Self.anna), "")
        XCTAssertEqual(wa.unreadMessages, 0)
        let shown = await r.model.whatsappAlertArrived(push(Self.anna))
        XCTAssertEqual(shown, .hide)
        await r.model.whatsappAlertOpened(push(Self.anna))
        XCTAssertNil(r.model.route, "no chat of a session that is over")
        r.model.whatsappChanged(try statusEvent(Self.status("connected")))
        XCTAssertNil(wa.status, "events don't bring it back")

        r.transport.answer("GET /v1/whatsapp/status", fixture: "whatsapp_status.json")
        r.transport.answer("GET /v1/whatsapp/chats", fixture: "whatsapp_chats_response.json")
        r.transport.answer("GET /v1/whatsapp/changes", body: Self.changes())
        device.enabled = true
        r.model.deviceChanged(device)
        await r.settle()
        XCTAssertFalse(wa.suspended)
        XCTAssertTrue(wa.shown)
        XCTAssertEqual(wa.chats.count, 3)
    }

    func testAServerKeyThatIsntTheEnrolledOneHidesWhatsApp() async throws {
        let r = rig()
        await linked(r)
        let wa = r.model.whatsapp
        r.model.pinMismatch()
        XCTAssertTrue(wa.suspended)
        XCTAssertTrue(wa.chats.isEmpty)
        XCTAssertNil(wa.status)
        let shown = await r.model.whatsappAlertArrived(push(Self.milo))
        XCTAssertEqual(shown, .hide)
    }

    func testAnAccountChangeEndsTheSessionForTheScreens() async throws {
        let r = rig()
        await linked(r)
        let wa = r.model.whatsapp
        await openAnna(r)
        r.transport.answer("POST /v1/whatsapp/search", fixture: "whatsapp_search_response.json")
        wa.setQuery("texel")
        await r.settle()
        XCTAssertFalse(wa.hits.isEmpty)
        let session = wa.session
        r.transport.answer("GET /v1/whatsapp/chats", fixture: "whatsapp_chats_response.json")
        r.transport.answer("GET /v1/whatsapp/changes", body: Self.changes())
        r.model.whatsappChanged(try statusEvent(Self.status("connected", linkedAt: "2026-12-19T11:00:00Z")))
        XCTAssertNotEqual(wa.session, session)
        XCTAssertNil(wa.openChatId)
        XCTAssertEqual(wa.query, "")
        XCTAssertTrue(wa.hits.isEmpty)
        await r.settle()
        XCTAssertFalse(r.paths().filter { $0 == "POST /v1/whatsapp/search" }.count > 1, "the old search isn't run for the new account")
    }

    // MARK: Keeping up with a chat on screen

    func testAResyncKeepsTheChatOnScreenAndReadsItAgain() async throws {
        let r = rig()
        await linked(r)
        await openAnna(r)
        let wa = r.model.whatsapp
        wa.setDraft("half a thought", for: Self.anna)
        r.transport.answer("GET /v1/whatsapp/changes", status: 410, body: #"{"error":{"code":"whatsapp_resync_required","message":"x"}}"#)
        r.transport.answer("GET /v1/whatsapp/chats", fixture: "whatsapp_chats_response.json")
        r.transport.answer("GET /v1/whatsapp/chats/\(Self.anna)/messages", fixture: "whatsapp_messages_response.json")
        r.transport.answer("GET /v1/whatsapp/changes", body: Self.changes())
        wa.catchUp()
        await r.settle()
        XCTAssertEqual(wa.openChatId, Self.anna)
        XCTAssertFalse(wa.gone.contains(Self.anna))
        XCTAssertEqual(wa.history[Self.anna]?.loaded, true)
        XCTAssertEqual(wa.messages[Self.anna]?.count, try annaPage().messages.count, "the thread is there again, not blank")
        XCTAssertEqual(count(r, "GET /v1/whatsapp/chats/\(Self.anna)/messages"), 2)
        XCTAssertEqual(wa.draft(Self.anna), "half a thought")
    }

    func testAPageReadBeforeARemovalDoesntBringTheMessageBack() async throws {
        let r = rig()
        await linked(r)
        let wa = r.model.whatsapp
        let gate = Gate()
        r.transport.hold("GET /v1/whatsapp/chats/\(Self.anna)/messages", until: gate)
        r.transport.answer("GET /v1/whatsapp/chats/\(Self.anna)/messages", fixture: "whatsapp_messages_response.json")
        wa.open(Self.anna)
        await yields()
        let removed = "wm_6c5b4a39281706f5e4d3c2b1a0998877"
        r.transport.answer("GET /v1/whatsapp/changes", body: Self.changes(removedMessages: [removed]))
        await wa.catchUpNow()
        gate.release()
        await r.settle()
        XCTAssertNil(wa.messages[Self.anna]?[removed], "removed after the page was read")
        XCTAssertNotNil(wa.messages[Self.anna]?["wm_8e7d6c5b4a39281706f5e4d3c2b1a090"])
    }

    func testAMessageThatArrivesDuringTheHistoryReadIsKept() async throws {
        let r = rig()
        await linked(r)
        let wa = r.model.whatsapp
        let gate = Gate()
        r.transport.hold("GET /v1/whatsapp/chats/\(Self.anna)/messages", until: gate)
        r.transport.answer("GET /v1/whatsapp/chats/\(Self.anna)/messages", fixture: "whatsapp_messages_response.json")
        wa.open(Self.anna)
        await yields()
        var fresh = try XCTUnwrap(try annaPage().messages.first)
        fresh.messageId = "wm_9f8e7d6c5b4a39281706f5e4d3c2b1a0"
        fresh.version = 125
        fresh.createdAt = "2026-12-19T09:45:00Z"
        fresh.text = "Here now"
        r.transport.answer("GET /v1/whatsapp/changes", body: try feed(messages: [fresh]))
        await wa.catchUpNow()
        gate.release()
        await r.settle()
        XCTAssertEqual(wa.messages[Self.anna]?[fresh.messageId]?.text, "Here now", "not lost to the older page")
        XCTAssertNotNil(wa.messages[Self.anna]?["wm_8e7d6c5b4a39281706f5e4d3c2b1a090"])
    }

    func testLaterArrivalWinsATieEvenWithASmallerId() throws {
        var first = try XCTUnwrap(try annaPage().messages.first)
        first.createdSeq = 10
        first.version = 14
        var last = first
        last.messageId = "wm_00000000000000000000000000000000"
        last.createdSeq = 11
        last.version = 11
        XCTAssertTrue(first.readOrder < last.readOrder)
    }

    func testAReadResponsePreviewWaitsForTheMessageInTheThread() async throws {
        let r = rig()
        await linked(r)
        let wa = r.model.whatsapp
        wa.setForeground(true)
        var page = try annaPage()
        page.messages[0].createdSeq = 10
        var fresh = page.messages[0]
        fresh.messageId = "wm_00000000000000000000000000000000"
        fresh.createdSeq = 11
        fresh.version = 125
        var chat = page.chat
        chat.version = 126
        chat.lastMessage = fresh
        let read = "POST /v1/whatsapp/chats/\(Self.anna)/read"
        r.transport.answer("GET /v1/whatsapp/chats/\(Self.anna)/messages", body: String(decoding: try LinkJSON.encode(page), as: UTF8.self))
        r.transport.answer(read, body: try chatJSON(chat))
        r.transport.answer("GET /v1/whatsapp/status", fixture: "whatsapp_status.json")
        wa.open(Self.anna)
        await r.settle()
        XCTAssertEqual(wa.chats[Self.anna]?.lastMessage?.messageId, fresh.messageId)
        XCTAssertNil(wa.messages[Self.anna]?[fresh.messageId])
        XCTAssertEqual(count(r, read), 1)

        chat.unread = 0
        chat.version += 1
        r.transport.answer(read, body: try chatJSON(chat))
        r.transport.answer("GET /v1/whatsapp/status", fixture: "whatsapp_status.json")
        r.transport.answer("GET /v1/whatsapp/changes", body: try feed(messages: [fresh]))
        await wa.catchUpNow()
        await r.settle()
        let reads = r.transport.requests.filter { $0.url.path.hasSuffix("/read") }
        let sent = try reads.map { try LinkJSON.decode(WhatsAppReadRequest.self, from: $0.body ?? Data()) }
        XCTAssertEqual(sent, [WhatsAppReadRequest(through: page.messages[0].messageId, throughSeq: 10),
                              WhatsAppReadRequest(through: fresh.messageId, throughSeq: 11)])
        XCTAssertEqual(wa.chats[Self.anna]?.unread, 0)
    }

    func testAMessageThatCameWhileReadingIsReadToo() async throws {
        let r = rig()
        await linked(r)
        let wa = r.model.whatsapp
        wa.setForeground(true)
        let gate = Gate()
        r.transport.answer("GET /v1/whatsapp/chats/\(Self.anna)/messages", fixture: "whatsapp_messages_response.json")
        r.transport.hold("POST /v1/whatsapp/chats/\(Self.anna)/read", until: gate)
        r.transport.answer("POST /v1/whatsapp/chats/\(Self.anna)/read", fixture: "whatsapp_chat_response.json")
        r.transport.answer("GET /v1/whatsapp/status", fixture: "whatsapp_status.json")
        r.transport.answer("POST /v1/whatsapp/chats/\(Self.anna)/read", fixture: "whatsapp_chat_response.json")
        r.transport.answer("GET /v1/whatsapp/status", fixture: "whatsapp_status.json")
        wa.open(Self.anna)
        await yields()
        XCTAssertEqual(count(r, "POST /v1/whatsapp/chats/\(Self.anna)/read"), 1)

        var fresh = try XCTUnwrap(try annaPage().messages.first)
        fresh.messageId = "wm_9f8e7d6c5b4a39281706f5e4d3c2b1a0"
        fresh.version = 125
        fresh.createdSeq = nil // An older server omits the sequence.
        fresh.createdAt = "2026-12-19T09:45:00Z"
        var chat = try XCTUnwrap(wa.chats[Self.anna])
        chat.version = 125
        chat.unread = 1
        chat.lastMessage = fresh
        chat.lastActivityAt = fresh.createdAt
        r.transport.answer("GET /v1/whatsapp/changes", body: try feed(chats: [chat], messages: [fresh]))
        await wa.catchUpNow()
        gate.release()
        await r.settle()
        let reads = r.transport.requests.filter { $0.method == "POST" && $0.url.path.hasSuffix("/read") }
        XCTAssertEqual(reads.count, 2)
        XCTAssertEqual(try JSONSerialization.jsonObject(with: reads[1].body ?? Data()) as? [String: String], ["through": fresh.messageId])
    }

    // MARK: Search

    func testSearchAddsContactNamesFoundHereAndKeepsEveryHitOfAChat() async throws {
        let r = rig()
        await linked(r)
        let wa = r.model.whatsapp
        let names = ContactNames([ContactCard(id: "m", name: "Friday Club", phones: [ContactPhone("+31623456789", label: "Mobile")])])
        var hits = try LinkJSON.decode(WhatsAppSearchResponse.self, from: Repo.fixture("whatsapp_search_response.json"))
        var second = try XCTUnwrap(hits.hits.first { $0.message != nil })
        let first = try XCTUnwrap(second.message?.messageId)
        second.message?.messageId = "wm_aa8b7c6d5e4f30211203a4b5c6d7e8f9"
        second.message?.text = "Friday works for me"
        hits.hits.append(second)
        r.transport.answer("POST /v1/whatsapp/search", body: String(decoding: try LinkJSON.encode(hits), as: UTF8.self))
        wa.setQuery("Friday")
        await r.settle()
        let rows = wa.searchRows(names: names, calendar: Self.utc)
        XCTAssertEqual(
            rows.map(\.id), [Self.milo, Self.texel, Self.texel + ":" + first, Self.texel + ":wm_aa8b7c6d5e4f30211203a4b5c6d7e8f9"],
            "the contact's name matched here first, then Link's chat and every message"
        )
        XCTAssertEqual(Set(rows.map(\.id)).count, rows.count)
        let search = try XCTUnwrap(r.transport.requests.last { $0.url.path == "/v1/whatsapp/search" })
        XCTAssertFalse(String(decoding: search.body ?? Data(), as: UTF8.self).contains("Club"), "contacts never go to Link")

        // One hit removed, the other edited so it no longer has the words: both go.
        var edited = try XCTUnwrap(second.message)
        edited.version += 10
        edited.text = "Never mind"
        r.transport.answer("GET /v1/whatsapp/changes", body: try feed(messages: [edited], removedMessages: [first]))
        wa.catchUp()
        await r.settle()
        XCTAssertEqual(wa.searchRows(names: names, calendar: Self.utc).map(\.id), [Self.milo, Self.texel])
    }

    // MARK: Alerts

    func testAnAlertForAChatBeyondTheFirstPageReadsThatChatByItsId() async throws {
        let r = rig()
        await linked(r)
        let wa = r.model.whatsapp
        let older = "wc_00112233445566778899aabbccddeeff"
        var chat = try XCTUnwrap(try fixtureChats().first { $0.chatId == Self.milo })
        chat.chatId = older
        chat.lastMessage = nil
        r.transport.answer("GET /v1/whatsapp/chats/\(older)", body: try chatJSON(chat))
        r.transport.answer("GET /v1/whatsapp/changes", body: Self.changes())
        await r.model.whatsappAlertOpened(push(older))
        XCTAssertEqual(r.model.route, .whatsapp(chatId: older))
        XCTAssertNotNil(wa.chats[older])

        let missing = "wc_ffeeddccbbaa99887766554433221100"
        r.transport.answer("GET /v1/whatsapp/chats/\(missing)", status: 404, body: Self.notFound)
        r.transport.answer("GET /v1/whatsapp/changes", body: Self.changes())
        await r.model.whatsappAlertOpened(push(missing))
        XCTAssertEqual(r.model.route, .whatsapp(chatId: nil), "Link has no such chat: the lane, never another chat")
        await r.settle()
    }
}
