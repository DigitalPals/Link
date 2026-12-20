import Foundation
import XCTest
@testable import LinkKit

/// WhatsApp on this phone (contract 4.20, design B): keeping up with the changes feed, sends
/// with one key and no retries, the checks around the account, alerts, and that nothing
/// private outlives the link or the sign-out. Every answer comes from the shared fixtures or
/// made-up values.
@MainActor
final class WhatsAppModelTests: XCTestCase {
    static let anna = "wc_4f1d2c3b5a6978e0a1b2c3d4e5f60718"
    static let milo = "wc_1c2d3e4f5a6b7c8d9e0fa1b2c3d4e5f6"
    static let texel = "wc_9a8b7c6d5e4f30211203a4b5c6d7e8f9"
    /// "3f9a1c0e7b2d4a68.120", the fixtures' store.
    static let cursor = "M2Y5YTFjMGU3YjJkNGE2OC4xMjA"
    static let key1 = "0f1e2d3c-4b5a-4968-8778-695a4b3c2d1e"
    static let key2 = "1a2b3c4d-5e6f-4a7b-8c9d-0e1f2a3b4c5d"

    static func changes(cursor: String = cursor, more: Bool = false, removedChats: [String] = [], removedMessages: [String] = []) -> String {
        let rc = removedChats.map { "\"\($0)\"" }.joined(separator: ",")
        let rm = removedMessages.map { "\"\($0)\"" }.joined(separator: ",")
        return #"{"chats":[],"messages":[],"removed_chat_ids":[\#(rc)],"removed_message_ids":[\#(rm)],"cursor":"\#(cursor)","more":\#(more)}"#
    }

    static func status(_ state: String, linkedAt: String = "2026-12-18T20:15:00Z", unread: Int = 3) -> String {
        let account = ["connecting", "connected", "disconnected", "blocked", "paused"].contains(state)
            ? #","account":{"number_redacted":"+31*******78","linked_at":"\#(linkedAt)"}"# : ""
        return #"{"state":"\#(state)","read_receipts":true\#(account),"unread_chats":1,"unread_messages":\#(unread),"limits":{"max_text_chars":1000}}"#
    }

    /// base64url of "<epoch>.<seq>".
    static func cursor(epoch: String, seq: Int) -> String {
        Data("\(epoch).\(seq)".utf8).base64EncodedString().replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
    }

    func rig(outbox: [WhatsAppOutboxEntry] = []) -> ModelRig {
        let r = ModelRig(enrolled: true, outbox: outbox)
        r.model.whatsapp.wait = { _ in }
        r.model.whatsapp.ownerCheck = { _ in .passed }
        return r
    }

    /// Status 200 (connected), the chats, nothing new since.
    func linked(_ r: ModelRig, status: String? = nil) async {
        if let status {
            r.transport.answer("GET /v1/whatsapp/status", body: status)
        } else {
            r.transport.answer("GET /v1/whatsapp/status", fixture: "whatsapp_status.json")
        }
        r.transport.answer("GET /v1/whatsapp/chats", fixture: "whatsapp_chats_response.json")
        r.transport.answer("GET /v1/whatsapp/changes", body: Self.changes())
        await r.model.whatsapp.refresh()
        await r.settle()
    }

    func openAnna(_ r: ModelRig) async {
        r.transport.answer("GET /v1/whatsapp/chats/\(Self.anna)/messages", fixture: "whatsapp_messages_response.json")
        r.transport.answer("POST /v1/whatsapp/chats/\(Self.anna)/read", fixture: "whatsapp_chat_response.json")
        r.transport.answer("GET /v1/whatsapp/status", fixture: "whatsapp_status.json")
        r.model.whatsapp.open(Self.anna)
        await r.settle()
    }

    func count(_ r: ModelRig, _ path: String) -> Int { r.paths().filter { $0.hasPrefix(path) }.count }

    // MARK: Availability

    func testAServerWithoutWhatsAppHidesItAndAsksForNoAlerts() async throws {
        let r = rig()
        r.tokens.alert = .token("ab12")
        r.transport.answer("GET /v1/whatsapp/status", status: 404, body: #"{"error":{"code":"not_found","message":"no"}}"#)
        await r.model.whatsapp.refresh()
        await r.settle()
        XCTAssertTrue(r.model.whatsapp.absent)
        XCTAssertFalse(r.model.whatsapp.shown)
        XCTAssertEqual(r.model.whatsapp.connection, .absent)
        XCTAssertEqual(r.model.whatsapp.unreadMessages, 0)
        XCTAssertEqual(r.paths(), ["GET /v1/whatsapp/status"], "no chats, no registration")
        XCTAssertFalse(r.local.whatsappSeen)
    }

    func testStatus200AsksForWhatsAppAlertsInThePushRegistration() async throws {
        let r = rig()
        r.tokens.alert = .token("ab12")
        r.transport.answer("PUT /v1/devices/self/push", fixture: "device_view.json")
        await linked(r)
        XCTAssertTrue(r.local.whatsappSeen)
        let put = try XCTUnwrap(r.paths().firstIndex(of: "PUT /v1/devices/self/push"))
        XCTAssertEqual(try r.body(put)["whatsapp_alerts"] as? Bool, true)
        XCTAssertTrue(r.local.whatsappAlertsSent)
        XCTAssertEqual(r.model.whatsapp.unreadMessages, 3)
    }

    func testNotificationsOffLeavesWhatsAppAlertsOut() async throws {
        let r = rig()
        r.tokens.alert = .off
        await linked(r)
        XCTAssertTrue(r.local.whatsappSeen)
        XCTAssertFalse(r.paths().contains("PUT /v1/devices/self/push"), "nothing to change: alerts stay off")
    }

    func testAnOlderServerRefusingTheFieldIsRegisteredAgainWithoutIt() async throws {
        try await checkOlderRegistration(status: 422, body: #"{"error":{"code":"invalid_field","message":"x","field":"whatsapp_alerts"}}"#)
    }

    func testPreWhatsAppServerRejectingUnknownFieldsKeepsCallAndTextPush() async throws {
        try await checkOlderRegistration(status: 400, body: #"{"error":{"code":"bad_request","message":"malformed JSON request body"}}"#)
    }

    private func checkOlderRegistration(status: Int, body: String) async throws {
        let r = rig()
        r.tokens.alert = .token("ab12")
        r.local.whatsappSeen = true
        r.transport.answer("PUT /v1/devices/self/push", status: status, body: body)
        r.transport.answer("PUT /v1/devices/self/push", fixture: "device_view.json")
        r.transport.answer("GET /v1/devices/self", fixture: "device_view.json")
        await r.model.refreshDevice()
        await r.settle()
        let puts = r.transport.requests.enumerated().filter { "\($0.element.method) \($0.element.url.path)" == "PUT /v1/devices/self/push" }.map(\.offset)
        XCTAssertEqual(puts.count, 2)
        guard puts.count == 2 else { return }
        XCTAssertEqual(try r.body(puts[0])["whatsapp_alerts"] as? Bool, true)
        XCTAssertNil(try r.body(puts[1])["whatsapp_alerts"])
        XCTAssertEqual(try r.body(puts[1])["alert_token"] as? String, "ab12")
        XCTAssertEqual(try r.body(puts[1])["token"] as? String, r.tokens.token)
        XCTAssertFalse(r.local.whatsappSeen)
        XCTAssertFalse(r.local.whatsappAlertsSent)
    }

    func testRegistrationRefusedTwiceDoesNotDropWhatsAppOrLoop() async throws {
        let r = rig()
        r.tokens.alert = .token("ab12")
        r.local.whatsappSeen = true
        r.transport.answer("GET /v1/devices/self", fixture: "device_view.json")
        for _ in 0..<2 {
            r.transport.answer("PUT /v1/devices/self/push", status: 400, body: #"{"error":{"code":"bad_request","message":"x"}}"#)
        }
        await r.model.refreshDevice()
        await r.settle()
        XCTAssertEqual(count(r, "PUT /v1/devices/self/push"), 2)
        XCTAssertTrue(r.local.whatsappSeen)
    }

    // MARK: Keeping up

    func testRefreshReadsTheChatsThenTheChanges() async throws {
        let r = rig()
        await linked(r)
        let wa = r.model.whatsapp
        XCTAssertEqual(Set(wa.chats.keys), [Self.anna, Self.milo, Self.texel])
        XCTAssertEqual(wa.connection, .connected(syncing: false))
        XCTAssertEqual(r.paths(), ["GET /v1/whatsapp/status", "GET /v1/whatsapp/chats", "GET /v1/whatsapp/changes"])
        let changes = try XCTUnwrap(r.transport.requests.last?.url)
        XCTAssertTrue(changes.query?.contains("since=\(Self.cursor)") == true)
        let rows = wa.rows(names: .none, calendar: SMSCalendar(timeZone: TimeZone(identifier: "UTC")!, today: date("2026-12-19T12:00:00Z")))
        XCTAssertEqual(rows.map(\.chatId), [Self.anna, Self.texel, Self.milo], "newest activity first")
        XCTAssertEqual(rows[1].preview, "Noor: Ferry is booked for the 27th ⛴️")
        XCTAssertTrue(rows[1].muted)
        XCTAssertTrue(rows[1].group)
    }

    func testChangesMergeByVersionDropRemovedIdsAndReadEveryPage() async throws {
        let r = rig()
        await linked(r)
        await openAnna(r)
        let wa = r.model.whatsapp
        XCTAssertNotNil(wa.messages[Self.anna]?["wm_7d6c5b4a3928170605f4e3d2c1b0a998"])
        let next = Self.cursor(epoch: "3f9a1c0e7b2d4a68", seq: 121)
        r.transport.answer("GET /v1/whatsapp/changes", body: Self.changes(cursor: next, more: true, removedMessages: ["wm_7d6c5b4a3928170605f4e3d2c1b0a998"]))
        r.transport.answer("GET /v1/whatsapp/changes", fixture: "whatsapp_changes_response.json")
        wa.catchUp()
        await r.settle()
        XCTAssertEqual(count(r, "GET /v1/whatsapp/changes"), 3, "the first catch-up, then two pages")
        XCTAssertTrue(r.transport.requests.last?.url.query?.contains("since=\(next)") == true)
        XCTAssertNil(wa.messages[Self.anna]?["wm_7d6c5b4a3928170605f4e3d2c1b0a998"], "removed")
        XCTAssertEqual(wa.messages[Self.anna]?["wm_e4d3c2b1a09988776655aa4433221100"]?.status, "failed", "a read chat gets its new messages")
        XCTAssertNil(wa.messages[Self.milo], "a chat never opened isn't read message by message")
        XCTAssertEqual(wa.chats[Self.milo]?.version, 125)
        XCTAssertEqual(wa.chats[Self.milo]?.lastMessage?.statusValue, .sent)

        // An older copy never replaces a newer one.
        var older = try XCTUnwrap(wa.chats[Self.milo])
        older.version = 1
        older.unread = 9
        let body = String(decoding: try LinkJSON.encode(WhatsAppChanges(chats: [older], cursor: Self.cursor(epoch: "3f9a1c0e7b2d4a68", seq: 130))), as: UTF8.self)
        r.transport.answer("GET /v1/whatsapp/changes", body: body)
        wa.catchUp()
        await r.settle()
        XCTAssertEqual(wa.chats[Self.milo]?.version, 125)
        XCTAssertEqual(wa.chats[Self.milo]?.unread, 0)
    }

    /// `410` for a cursor of the same store (too old): what was read is read again from the
    /// start; drafts stay, as the ids do.
    func testResyncRequiredReadsTheStoreAgainAndKeepsDrafts() async throws {
        let r = rig()
        await linked(r)
        let wa = r.model.whatsapp
        r.transport.answer("PUT /v1/whatsapp/chats/\(Self.anna)/typing", status: 204)
        wa.setDraft("half a thought", for: Self.anna)
        await wa.settle()
        XCTAssertEqual(count(r, "PUT /v1/whatsapp/chats/\(Self.anna)/typing"), 1)
        r.transport.answer("GET /v1/whatsapp/changes", status: 410, body: #"{"error":{"code":"whatsapp_resync_required","message":"x"}}"#)
        r.transport.answer("GET /v1/whatsapp/chats", fixture: "whatsapp_chats_response.json")
        r.transport.answer("GET /v1/whatsapp/changes", body: Self.changes())
        wa.catchUp()
        await r.settle()
        XCTAssertEqual(Array(r.paths().suffix(3)), ["GET /v1/whatsapp/changes", "GET /v1/whatsapp/chats", "GET /v1/whatsapp/changes"])
        XCTAssertEqual(wa.chats.count, 3)
        XCTAssertEqual(wa.draft(Self.anna), "half a thought", "the same store: its ids and the drafts for them stay")
    }

    func testANewStoreInTheCursorDropsWhatWasHeld() async throws {
        let r = rig()
        await linked(r)
        let wa = r.model.whatsapp
        r.transport.answer("PUT /v1/whatsapp/chats/\(Self.anna)/typing", status: 204)
        wa.setDraft("for the old store", for: Self.anna)
        await wa.settle()
        XCTAssertEqual(count(r, "PUT /v1/whatsapp/chats/\(Self.anna)/typing"), 1)
        r.transport.answer("GET /v1/whatsapp/changes", body: Self.changes(cursor: Self.cursor(epoch: "aaaa0000bbbb1111", seq: 1)))
        r.transport.answer("GET /v1/whatsapp/chats", fixture: "whatsapp_chats_response.json")
        r.transport.answer("GET /v1/whatsapp/changes", body: Self.changes())
        wa.catchUp()
        await r.settle()
        XCTAssertEqual(wa.draft(Self.anna), "")
        XCTAssertEqual(Array(r.paths().suffix(2)), ["GET /v1/whatsapp/chats", "GET /v1/whatsapp/changes"])
    }

    func testAFloodOfEventsIsAHandfulOfReads() async throws {
        let r = rig()
        await linked(r)
        let wa = r.model.whatsapp
        let gate = Gate()
        r.transport.hold("GET /v1/whatsapp/changes", until: gate)
        r.transport.answer("GET /v1/whatsapp/changes", body: Self.changes())
        r.transport.answer("GET /v1/whatsapp/changes", body: Self.changes())
        func flood() {
            for i in 0..<100 {
                r.model.whatsappChanged(WhatsAppEvent(kind: i % 2 == 0 ? "message" : "chat", chatId: Self.anna, messageId: "wm_8e7d6c5b4a39281706f5e4d3c2b1a090"))
            }
        }
        flood()
        for _ in 0..<50 { await Task.yield() }
        XCTAssertEqual(count(r, "GET /v1/whatsapp/changes"), 2, "one read for the first hundred")
        // More while that read is on its way: one more read after it, however many.
        flood()
        for _ in 0..<50 { await Task.yield() }
        gate.release()
        await r.settle()
        XCTAssertEqual(count(r, "GET /v1/whatsapp/changes"), 3, "the first catch-up, one in flight and one after it")
    }

    func testEventsOfAnUnknownKindAndBadTypingAreIgnored() async throws {
        let r = rig()
        await linked(r)
        let before = r.paths()
        r.model.whatsappChanged(WhatsAppEvent(kind: "reaction"))
        r.model.whatsappChanged(WhatsAppEvent(kind: "typing", typing: WhatsAppTypingEvent(chatId: "0612345678", state: "typing", expiresAt: "2026-12-10T21:05:00Z")))
        r.model.whatsappChanged(WhatsAppEvent(kind: "typing"))
        await r.settle()
        XCTAssertEqual(r.paths(), before)
        XCTAssertTrue(r.model.whatsapp.typing.isEmpty)
    }

    func testTypingShowsUntilItExpires() async throws {
        let r = rig()
        await linked(r)
        let wa = r.model.whatsapp
        let release = Gate()
        wa.wait = { _ in await release.wait() }
        r.model.whatsappChanged(WhatsAppEvent(
            kind: "typing", typing: WhatsAppTypingEvent(chatId: Self.texel, state: "typing", senderName: "Noor", expiresAt: "2026-12-10T21:04:20Z")
        ))
        for _ in 0..<20 { await Task.yield() }
        XCTAssertNotNil(wa.typingNow(Self.texel))
        let cal = SMSCalendar(timeZone: TimeZone(identifier: "UTC")!, today: date("2026-12-10T21:00:00Z"))
        XCTAssertEqual(wa.rows(names: .none, calendar: cal).first { $0.chatId == Self.texel }?.preview, "Noor is typing…")
        r.clock.now = date("2026-12-10T21:04:30Z")
        XCTAssertNil(wa.typingNow(Self.texel), "past its expiry")
        release.release()
        await r.settle()
        XCTAssertTrue(wa.typing.isEmpty)
    }

    func testOpeningAChatReadsItsMessagesAndMarksThemRead() async throws {
        let r = rig()
        await linked(r)
        r.model.whatsapp.setForeground(true)
        let before = r.paths().count
        await openAnna(r)
        let sent = Array(r.paths().dropFirst(before))
        XCTAssertTrue(sent.contains("GET /v1/whatsapp/chats/\(Self.anna)/messages"))
        let read = try XCTUnwrap(r.transport.requests.lastIndex { $0.url.path.hasSuffix("/read") })
        XCTAssertEqual(try r.body(read)["through"] as? String, "wm_8e7d6c5b4a39281706f5e4d3c2b1a090", "the newest received message")
        XCTAssertFalse(r.model.whatsapp.history[Self.anna]?.atStart ?? true, "there is an older page")
    }

    func testAChatOpenInTheBackgroundIsNotMarkedRead() async throws {
        let r = rig()
        await linked(r)
        await openAnna(r)
        XCTAssertFalse(r.paths().contains { $0.hasSuffix("/read") }, "Link isn't in front")
    }

    func testHistoryBoundaryLoadsFromPrimaryPhoneAndOffersRetryAfterEmptyReply() async throws {
        let r = rig()
        await linked(r)
        await openAnna(r)
        let wa = r.model.whatsapp
        let path = "GET /v1/whatsapp/chats/\(Self.anna)/messages"
        r.transport.answer(path, fixture: "whatsapp_history_page.json")
        wa.loadOlder(Self.anna)
        await r.settle()
        let cursor = try XCTUnwrap(wa.history[Self.anna]?.historyBefore)
        let page = try LinkJSON.decode(WhatsAppMessagesResponse.self, from: Repo.fixture("whatsapp_history_page.json"))
        XCTAssertEqual(wa.messages[Self.anna]?.count, 7)
        let empty = WhatsAppMessagesResponse(chat: page.chat, messages: [], cursor: Self.cursor)
        r.transport.answer(path, body: String(decoding: try LinkJSON.encode(empty), as: UTF8.self))
        wa.loadOlder(Self.anna)
        await r.settle()
        XCTAssertTrue(r.transport.requests.last?.url.query?.contains("before=" + cursor) == true)
        XCTAssertEqual(wa.history[Self.anna]?.retryOlder, true)
        XCTAssertFalse(wa.history[Self.anna]?.atStart ?? true)
        var earlier = page.messages[0]
        earlier.messageId = "wm_0033445566778899aabbccddeeff0011"
        earlier.createdAt = "2026-12-16T08:00:00Z"
        let reply = WhatsAppMessagesResponse(chat: page.chat, messages: [earlier], cursor: Self.cursor)
        r.transport.answer(path, body: String(decoding: try LinkJSON.encode(reply), as: UTF8.self))
        wa.loadOlder(Self.anna)
        await r.settle()
        XCTAssertEqual(wa.history[Self.anna]?.retryOlder, false)
        XCTAssertNil(wa.history[Self.anna]?.historyBefore)
        XCTAssertTrue(wa.history[Self.anna]?.atStart == true)
        XCTAssertEqual(wa.messages[Self.anna]?.count, 8)
    }

    func testOlderPagesUntilLinksHistoryStarts() async throws {
        let r = rig()
        await linked(r)
        await openAnna(r)
        let wa = r.model.whatsapp
        let body = #"{"chat":\#(String(decoding: try LinkJSON.encode(wa.chats[Self.anna]!), as: UTF8.self)),"messages":[],"cursor":"\#(Self.cursor)"}"#
        r.transport.answer("GET /v1/whatsapp/chats/\(Self.anna)/messages", body: body)
        wa.loadOlder(Self.anna)
        await r.settle()
        let url = try XCTUnwrap(r.transport.requests.last?.url)
        XCTAssertTrue(url.query?.contains("before=") == true)
        XCTAssertTrue(wa.history[Self.anna]?.atStart == true)
        let items = wa.thread(Self.anna, names: .none, calendar: SMSCalendar(timeZone: TimeZone(identifier: "UTC")!, today: date("2026-12-19T12:00:00Z")))
        guard case .historyStart(let line) = items.first else { return XCTFail("history start first") }
        XCTAssertTrue(line.contains("Older ones are on your primary phone"))
    }

    // MARK: Sending

    func testOnlyAConnectedLinkSends() async throws {
        for state in ["paused", "connecting", "disconnected", "blocked"] {
            let r = rig()
            await linked(r, status: Self.status(state))
            let wa = r.model.whatsapp
            wa.setDraft("On my way", for: Self.anna)
            guard case .unavailable = wa.send(chatId: Self.anna) else { return XCTFail("\(state) sends nothing") }
            await r.settle()
            XCTAssertFalse(r.paths().contains("POST /v1/whatsapp/messages"), state)
            XCTAssertEqual(wa.draft(Self.anna), "On my way", "the draft stays (\(state))")
        }
    }

    func testASendGoesOnceWithItsOwnKeyAndAnAnsweredOneSettles() async throws {
        let r = rig()
        await linked(r)
        let wa = r.model.whatsapp
        wa.setDraft("Sending it now", for: Self.milo)
        r.transport.answer("POST /v1/whatsapp/messages", status: 201, fixture: "whatsapp_message_response.json")
        guard case .started(let key) = wa.send(chatId: Self.milo) else { return XCTFail("started") }
        XCTAssertEqual(r.outbox.held.map(\.key), [key], "kept before it went")
        XCTAssertEqual(wa.draft(Self.milo), "")
        XCTAssertEqual(wa.pending.count, 1)
        await r.settle()
        let post = try XCTUnwrap(r.transport.requests.first { $0.method == "POST" && $0.url.path == "/v1/whatsapp/messages" })
        XCTAssertEqual(post.headers["Idempotency-Key"], key)
        XCTAssertTrue(WhatsAppText.validKey(key))
        XCTAssertEqual(try JSONSerialization.jsonObject(with: post.body ?? Data()) as? [String: String], ["chat_id": Self.milo, "text": "Sending it now"])
        XCTAssertTrue(wa.pending.isEmpty)
        XCTAssertTrue(r.outbox.held.isEmpty, "settled: nothing kept")
        XCTAssertEqual(wa.chats[Self.milo]?.lastMessage?.messageId, "wm_0f5e4d3c2b1a09988776655aa4433221")
    }

    func testABadTextIsNotSent() async throws {
        let r = rig()
        await linked(r)
        let wa = r.model.whatsapp
        wa.setDraft("   ", for: Self.anna)
        XCTAssertEqual(wa.send(chatId: Self.anna), .problem(WhatsAppText.textProblem(.empty)))
        wa.setDraft(String(repeating: "a", count: 1001), for: Self.anna)
        XCTAssertEqual(wa.send(chatId: Self.anna), .problem(WhatsAppText.textProblem(.tooLong)))
        await r.settle()
        XCTAssertFalse(r.paths().contains("POST /v1/whatsapp/messages"))
    }

    func testNoAnswerLeavesItInDoubtAndNothingSendsItAgain() async throws {
        let r = rig()
        await linked(r)
        let wa = r.model.whatsapp
        wa.setDraft("Be there in 2 min", for: Self.anna)
        r.transport.fail("POST /v1/whatsapp/messages", TransportError.unreachable("timed out"))
        wa.send(chatId: Self.anna)
        await r.settle()
        XCTAssertEqual(wa.pending.first?.state, .unsure)
        XCTAssertEqual(r.outbox.held.map(\.key), wa.pending.map(\.key), "kept until its outcome is known")

        // Foreground, the stream, a refresh: asked about (never sent) once more.
        r.transport.answer("GET /v1/whatsapp/status", fixture: "whatsapp_status.json")
        r.transport.answer("GET /v1/whatsapp/changes", body: Self.changes())
        r.transport.fail("GET /v1/whatsapp/sends/", TransportError.unreachable("still down"))
        await wa.refresh()
        await r.settle()
        XCTAssertEqual(count(r, "POST /v1/whatsapp/messages"), 1, "one try, ever")
        XCTAssertEqual(count(r, "GET /v1/whatsapp/sends/"), 1)
        XCTAssertEqual(wa.pending.first?.state, .unsure)

        // Check now: Link has it.
        r.transport.answer("GET /v1/whatsapp/sends/", fixture: "whatsapp_send_response_queued.json")
        wa.perform(.checkNow, on: try XCTUnwrap(wa.pending.first?.id))
        XCTAssertEqual(wa.pending.first?.state, .checking)
        await r.settle()
        XCTAssertTrue(wa.pending.isEmpty)
        XCTAssertEqual(count(r, "POST /v1/whatsapp/messages"), 1)
        XCTAssertTrue(r.outbox.held.isEmpty)
    }

    func testAFencedKeyIsNotSentAndSendAgainUsesANewKey() async throws {
        let r = rig()
        await linked(r)
        let wa = r.model.whatsapp
        wa.setDraft("Be there in 2 min", for: Self.anna)
        r.transport.answer("POST /v1/whatsapp/messages", status: 503, body: #"{"error":{"code":"whatsapp_unavailable","message":"x"}}"#)
        wa.send(chatId: Self.anna)
        await r.settle()
        XCTAssertEqual(wa.pending.first?.state, .unsure, "a 5xx is never taken for a failure")
        let first = try XCTUnwrap(wa.pending.first?.key)
        r.transport.answer("GET /v1/whatsapp/sends/\(first)", status: 404, body: #"{"error":{"code":"not_found","message":"x"}}"#)
        r.transport.answer("GET /v1/whatsapp/status", fixture: "whatsapp_status.json")
        wa.perform(.checkNow, on: WhatsAppText.pendingPrefix + first)
        await r.settle()
        guard case .notSent = wa.pending.first?.state else { return XCTFail("fenced: not sent") }
        XCTAssertTrue(r.outbox.held.isEmpty, "its outcome is known")

        r.transport.answer("POST /v1/whatsapp/messages", status: 202, fixture: "whatsapp_send_response_queued.json")
        wa.perform(.sendAgain, on: WhatsAppText.pendingPrefix + first)
        await r.settle()
        let keys = r.transport.requests.filter { $0.method == "POST" && $0.url.path == "/v1/whatsapp/messages" }.compactMap { $0.headers["Idempotency-Key"] }
        XCTAssertEqual(keys.count, 2)
        XCTAssertNotEqual(keys[0], keys[1], "a new message, a new key")
        XCTAssertTrue(wa.pending.isEmpty)
    }

    func testA404FromAnotherAccountIsNoProofItWasntSent() async throws {
        let r = rig()
        await linked(r)
        let wa = r.model.whatsapp
        wa.setDraft("Hi", for: Self.anna)
        r.transport.fail("POST /v1/whatsapp/messages", TransportError.unreachable("x"))
        wa.send(chatId: Self.anna)
        await r.settle()
        // Link was linked to another account meanwhile: what was held goes, the send too.
        r.model.whatsappChanged(WhatsAppEvent(kind: "status", status: try LinkJSON.decode(WhatsAppStatus.self, from: Data(Self.status("connected", linkedAt: "2026-12-19T11:00:00Z").utf8))))
        XCTAssertTrue(wa.pending.isEmpty)
        XCTAssertTrue(r.outbox.held.isEmpty)
        XCTAssertTrue(wa.chats.isEmpty)
    }

    func testARefusedSendIsNotSentAndNotRetried() async throws {
        let r = rig()
        await linked(r)
        let wa = r.model.whatsapp
        wa.setDraft("Hi", for: Self.anna)
        r.transport.answer("POST /v1/whatsapp/messages", status: 409, fixture: "error_whatsapp_paused.json")
        r.transport.answer("GET /v1/whatsapp/status", body: Self.status("paused"))
        wa.send(chatId: Self.anna)
        await r.settle()
        XCTAssertEqual(wa.pending.first?.state, .notSent("WhatsApp is paused on Link."))
        XCTAssertEqual(wa.connection, .paused)
        wa.perform(.sendAgain, on: try XCTUnwrap(wa.pending.first?.id))
        await r.settle()
        XCTAssertEqual(count(r, "POST /v1/whatsapp/messages"), 1, "paused: Send again sends nothing")
        wa.perform(.discard, on: try XCTUnwrap(wa.pending.first?.id))
        XCTAssertTrue(wa.pending.isEmpty)
    }

    func testASendCutOffByTheAppEndingIsAskedAboutNeverSent() async throws {
        let entry = WhatsAppOutboxEntry(
            key: Self.key1, chatId: Self.milo, to: nil, text: "Sending it now", startedAt: date("2026-12-10T21:00:00Z"), account: "2026-12-18T20:15:00Z",
            deviceId: ModelRig.credentials.deviceId
        )
        let stranger = WhatsAppOutboxEntry(key: Self.key2, chatId: Self.milo, to: nil, text: "x", startedAt: date("2026-12-10T21:00:00Z"), account: nil, deviceId: "another")
        let r = rig(outbox: [entry, stranger])
        r.model.whatsapp.reloadOutbox()
        XCTAssertEqual(r.model.whatsapp.pending.map(\.key), [Self.key1], "only this phone's")
        XCTAssertEqual(r.model.whatsapp.pending.first?.state, .unsure)
        r.transport.answer("GET /v1/whatsapp/sends/\(Self.key1)", fixture: "whatsapp_message_response.json")
        await linked(r)
        XCTAssertFalse(r.paths().contains("POST /v1/whatsapp/messages"))
        XCTAssertTrue(r.paths().contains("GET /v1/whatsapp/sends/\(Self.key1)"))
        XCTAssertTrue(r.model.whatsapp.pending.isEmpty)
    }

    func testAnUncertainMessageIsCheckedNeverSent() async throws {
        let r = rig()
        await linked(r)
        await openAnna(r)
        let wa = r.model.whatsapp
        let id = "wm_7d6c5b4a3928170605f4e3d2c1b0a998"
        let cal = SMSCalendar(timeZone: TimeZone(identifier: "UTC")!, today: date("2026-12-19T12:00:00Z"))
        var bubble: WhatsAppBubble?
        for item in wa.thread(Self.anna, names: .none, calendar: cal) {
            if case .bubble(let b) = item, b.id == id { bubble = b }
        }
        XCTAssertEqual(bubble?.meta, .unsure)
        XCTAssertEqual(bubble?.actions, [.checkNow])
        var settled = try XCTUnwrap(wa.messages[Self.anna]?[id])
        settled.status = "delivered"
        settled.version = 140
        r.transport.answer("GET /v1/whatsapp/messages/\(id)", body: String(decoding: try LinkJSON.encode(WhatsAppMessageResponse(message: settled)), as: UTF8.self))
        wa.perform(.checkNow, on: id)
        XCTAssertTrue(wa.checking.contains(id))
        await r.settle()
        XCTAssertEqual(wa.messages[Self.anna]?[id]?.statusValue, .delivered)
        XCTAssertFalse(r.paths().contains("POST /v1/whatsapp/messages"))
    }

    func testANewChatByNumberIsLookedUpThenSentOnlyByTap() async throws {
        let r = rig()
        await linked(r)
        let wa = r.model.whatsapp
        r.transport.answer("POST /v1/whatsapp/lookup", body: #"{"on_whatsapp":true}"#)
        wa.lookUpNumber("06 4567 8901")
        await r.settle()
        XCTAssertEqual(wa.lookup("+31645678901"), .onWhatsApp(chatId: nil))
        let lookup = try XCTUnwrap(r.transport.requests.last)
        XCTAssertFalse(lookup.url.absoluteString.contains("4567"), "the number goes in the body")
        XCTAssertFalse(r.paths().contains("POST /v1/whatsapp/messages"), "looking up sends nothing")
        r.transport.answer("POST /v1/whatsapp/messages", status: 202, fixture: "whatsapp_send_response_queued.json")
        guard case .started = wa.send(to: "06 4567 8901", text: "Hello") else { return XCTFail("started") }
        await r.settle()
        let post = try XCTUnwrap(r.transport.requests.last)
        XCTAssertEqual(try JSONSerialization.jsonObject(with: post.body ?? Data()) as? [String: String], ["to": "+31645678901", "text": "Hello"])
        XCTAssertEqual(wa.startedChat?.chatId, Self.anna)
        XCTAssertEqual(wa.startedChat?.to, "+31645678901", "New message follows it only while it shows this number")
    }

    func testANumberNotOnWhatsAppSendsNothing() async throws {
        let r = rig()
        await linked(r)
        let wa = r.model.whatsapp
        r.transport.answer("POST /v1/whatsapp/lookup", body: #"{"on_whatsapp":false}"#)
        wa.lookUpNumber("+31645678901")
        await r.settle()
        XCTAssertEqual(wa.lookup("+31645678901"), .notOnWhatsApp)
        guard case .unavailable = wa.send(to: "+31645678901", text: "Hi") else { return XCTFail() }
    }

    // MARK: Drafts, typing, quick replies

    func testDraftsAreKeptPerChatAndTypingIsSentAtMostEveryFewSeconds() async throws {
        let r = rig()
        await linked(r)
        let wa = r.model.whatsapp
        r.transport.answer("PUT /v1/whatsapp/chats/\(Self.anna)/typing", status: 204)
        r.transport.answer("PUT /v1/whatsapp/chats/\(Self.anna)/typing", status: 204)
        r.transport.answer("PUT /v1/whatsapp/chats/\(Self.anna)/typing", status: 204)
        wa.setDraft("O", for: Self.anna)
        wa.setDraft("On", for: Self.anna)
        wa.setDraft("On my", for: Self.anna)
        wa.setDraft("Dinner", for: Self.milo)
        await r.settle()
        XCTAssertEqual(wa.draft(Self.anna), "On my")
        XCTAssertEqual(wa.draft(Self.milo), "Dinner")
        XCTAssertEqual(count(r, "PUT /v1/whatsapp/chats/\(Self.anna)/typing"), 1)
        wa.setDraft("", for: Self.anna)
        await r.settle()
        let stopped = try XCTUnwrap(r.transport.requests.last { $0.url.path.hasSuffix("\(Self.anna)/typing") })
        XCTAssertEqual(try JSONSerialization.jsonObject(with: stopped.body ?? Data()) as? [String: String], ["state": "stopped"])
    }

    /// No fixed replies any more: only Link's, for the open chat, once turned on
    /// (WhatsAppPhotoTests covers them).
    func testNoRepliesWithoutReplySuggestions() async throws {
        let r = rig()
        await linked(r)
        await openAnna(r)
        let wa = r.model.whatsapp
        XCTAssertEqual(wa.quickReplies(Self.anna), [], "Anna wrote last, but suggestions are off")
        XCTAssertFalse(r.paths().contains { $0.hasSuffix("/suggestions") })
        XCTAssertFalse(r.paths().contains("POST /v1/whatsapp/messages"))
    }

    func testMovingADraftToTextsOnlyForADirectChatAndItNeverOverwrites() async throws {
        let r = rig()
        await linked(r)
        let wa = r.model.whatsapp
        wa.setDraft("See you at 10", for: Self.anna)
        let moved = try XCTUnwrap(wa.takeDraftForText(Self.anna))
        XCTAssertEqual(moved.peer, "+31612345678")
        XCTAssertEqual(wa.draft(Self.anna), "")
        XCTAssertEqual(WhatsAppText.appendDraft("Running late.", moved.text), "Running late. See you at 10")
        XCTAssertEqual(WhatsAppText.appendDraft("", moved.text), "See you at 10")
        XCTAssertEqual(WhatsAppText.appendDraft("Hi\n", moved.text), "Hi\nSee you at 10")
        wa.setDraft("Snacks?", for: Self.texel)
        XCTAssertNil(wa.takeDraftForText(Self.texel), "a group is never a text")
        XCTAssertEqual(wa.draft(Self.texel), "Snacks?")
        await r.settle()
        XCTAssertFalse(r.paths().contains { $0.hasPrefix("POST /v1/sms") || $0 == "POST /v1/whatsapp/messages" }, "moving sends nothing")
    }

    func testTheSMSPeerIsNeverAGroupOrARefusedNumber() throws {
        let direct = WhatsAppChat(chatId: Self.anna, version: 1, kind: "direct", phone: "+31612345678", canSend: true, lastActivityAt: "2026-12-19T09:41:00Z")
        XCTAssertEqual(WhatsAppText.smsPeer(direct), "+31612345678")
        var group = direct
        group.kind = "group"
        XCTAssertNil(WhatsAppText.smsPeer(group))
        var premium = direct
        premium.phone = "+319001234567"
        XCTAssertNil(WhatsAppText.smsPeer(premium), "SMS's own rules decide")
        var none = direct
        none.phone = nil
        XCTAssertNil(WhatsAppText.smsPeer(none))
    }

    // MARK: Managing the link

    func testChangesNeedThePhonesOwnCheck() async throws {
        let r = rig()
        await linked(r)
        let wa = r.model.whatsapp
        wa.ownerCheck = { _ in .noScreenLock }
        wa.setPaused(true)
        wa.askUnlink()
        wa.startLinking()
        await r.settle()
        XCTAssertFalse(r.paths().contains { $0.hasPrefix("PATCH") || $0.hasPrefix("POST /v1/whatsapp/unlink") || $0.hasPrefix("POST /v1/whatsapp/link") })
        XCTAssertFalse(wa.unlinkAsked)
        XCTAssertNotNil(wa.lockMessage)
    }

    func testPauseAndResumeAfterTheCheck() async throws {
        let r = rig()
        await linked(r)
        let wa = r.model.whatsapp
        r.transport.answer("PATCH /v1/whatsapp/settings", body: Self.status("paused"))
        wa.setPaused(true)
        await r.settle()
        let patch = try XCTUnwrap(r.transport.requests.last)
        XCTAssertEqual(try JSONSerialization.jsonObject(with: patch.body ?? Data()) as? [String: Bool], ["paused": true])
        XCTAssertEqual(wa.connection, .paused)
        XCTAssertFalse(wa.chats.isEmpty, "paused keeps the history")
        r.transport.answer("PATCH /v1/whatsapp/settings", status: 403, body: #"{"error":{"code":"home_lan_only","message":"x"}}"#)
        wa.setPaused(false)
        await r.settle()
        XCTAssertEqual(wa.error, PhonesRules.homeOnly)
        XCTAssertEqual(wa.connection, .paused)
    }

    func testUnlinkOnlyAfterConfirmationAndEverythingGoes() async throws {
        let r = rig()
        await linked(r)
        let wa = r.model.whatsapp
        wa.setDraft("never sent", for: Self.anna)
        wa.askUnlink()
        await r.settle()
        XCTAssertTrue(wa.unlinkAsked)
        XCTAssertFalse(r.paths().contains("POST /v1/whatsapp/unlink"), "asked, not sent")
        r.transport.answer("POST /v1/whatsapp/unlink", fixture: "whatsapp_unlink_response.json")
        wa.confirmUnlink()
        await r.settle()
        let post = try XCTUnwrap(r.transport.requests.last)
        XCTAssertEqual(try JSONSerialization.jsonObject(with: post.body ?? Data()) as? [String: String], ["confirm": "unlink"])
        XCTAssertTrue(wa.chats.isEmpty)
        XCTAssertEqual(wa.draft(Self.anna), "")
        XCTAssertEqual(wa.connection, .notLinked)
        XCTAssertEqual(wa.toast, WhatsAppText.unlinked, "remote_removed: nothing left on your primary phone")
    }

    func testTheQRCodeIsMemoryOnlyAndGoesWhenAccessEnds() async throws {
        let r = rig()
        await linked(r, status: Self.status("unlinked"))
        let wa = r.model.whatsapp
        XCTAssertEqual(wa.connection, .notLinked)
        let hold = Gate()
        wa.wait = { _ in await hold.wait() }
        r.transport.answer("POST /v1/whatsapp/link", fixture: "whatsapp_link_code.json")
        wa.startLinking()
        for _ in 0..<100 { await Task.yield() }
        XCTAssertNotNil(wa.linkCode)
        XCTAssertFalse(String(describing: wa.linkCode!).contains(wa.linkCode!.code), "never printed")
        r.model.foreground(false)
        XCTAssertNil(wa.linkCode, "gone in the background")
        XCTAssertFalse(wa.unlocked)
        hold.release()
        await r.settle()
        XCTAssertEqual(count(r, "POST /v1/whatsapp/link"), 1, "no renewal after access ended")
    }

    func testLinkingStopsWhenLinked() async throws {
        let r = rig()
        await linked(r, status: Self.status("unlinked"))
        let wa = r.model.whatsapp
        let hold = Gate()
        wa.wait = { _ in await hold.wait() }
        r.transport.answer("POST /v1/whatsapp/link", fixture: "whatsapp_link_code.json")
        wa.startLinking()
        for _ in 0..<100 { await Task.yield() }
        XCTAssertNotNil(wa.linkCode)
        r.transport.answer("GET /v1/whatsapp/chats", fixture: "whatsapp_chats_response.json")
        r.transport.answer("GET /v1/whatsapp/changes", body: Self.changes())
        r.model.whatsappChanged(WhatsAppEvent(kind: "status", status: try LinkJSON.decode(WhatsAppStatus.self, from: Data(Self.status("connected").utf8))))
        XCTAssertNil(wa.linkCode)
        XCTAssertFalse(wa.linking)
        hold.release()
        await r.settle()
        XCTAssertEqual(count(r, "POST /v1/whatsapp/link"), 1)
        XCTAssertEqual(wa.chats.count, 3, "linked: the chats are read")
    }

    // MARK: Alerts and sign-out

    func testAnAlertForTheOpenChatDoesntShow() async throws {
        let r = rig()
        await linked(r)
        await openAnna(r)
        r.transport.answer("GET /v1/whatsapp/changes", body: Self.changes())
        r.transport.answer("GET /v1/whatsapp/changes", body: Self.changes())
        let push = WhatsAppAlertPush(chatId: Self.anna, expiresAt: date("2026-12-19T10:00:00Z"), sentAt: date("2026-12-19T09:50:00Z"))
        let open = await r.model.whatsappAlertArrived(push)
        XCTAssertEqual(open, .hide)
        let other = await r.model.whatsappAlertArrived(WhatsAppAlertPush(chatId: Self.milo, expiresAt: push.expiresAt, sentAt: push.sentAt))
        XCTAssertEqual(other, .show)
        await r.settle()
        XCTAssertGreaterThanOrEqual(count(r, "GET /v1/whatsapp/changes"), 2, "a push makes it catch up")
    }

    func testATappedAlertOpensTheChat() async throws {
        let r = rig()
        await linked(r)
        r.transport.answer("GET /v1/whatsapp/status", fixture: "whatsapp_status.json")
        r.transport.answer("GET /v1/whatsapp/changes", body: Self.changes())
        await r.model.whatsappAlertOpened(WhatsAppAlertPush(chatId: Self.milo, expiresAt: date("2026-12-19T10:00:00Z"), sentAt: date("2026-12-19T09:50:00Z")))
        XCTAssertEqual(r.model.route, .whatsapp(chatId: Self.milo))
    }

    func testSignOutLeavesNothingOfWhatsApp() async throws {
        let r = rig()
        await linked(r)
        let wa = r.model.whatsapp
        wa.setDraft("private", for: Self.anna)
        r.transport.fail("POST /v1/whatsapp/messages", TransportError.unreachable("x"))
        wa.setDraft("in doubt", for: Self.milo)
        wa.send(chatId: Self.milo)
        await r.settle()
        XCTAssertFalse(r.outbox.held.isEmpty)
        r.model.signOutHere()
        XCTAssertTrue(wa.chats.isEmpty)
        XCTAssertTrue(wa.drafts.isEmpty)
        XCTAssertTrue(wa.pending.isEmpty)
        XCTAssertNil(wa.status)
        XCTAssertTrue(r.outbox.held.isEmpty)
        XCTAssertFalse(r.local.whatsappSeen)
    }

    func testNothingPrivateIsLogged() async throws {
        let r = rig()
        await linked(r)
        await openAnna(r)
        let wa = r.model.whatsapp
        wa.setDraft("Meet at Damstraat 12", for: Self.anna)
        r.transport.fail("POST /v1/whatsapp/messages", TransportError.unreachable("x"))
        wa.send(chatId: Self.anna)
        r.transport.answer("POST /v1/whatsapp/search", fixture: "whatsapp_search_response.json")
        wa.setQuery("boat tour")
        await r.settle()
        let all = r.logs.all.joined(separator: "\n")
        for secret in ["Damstraat", "boat tour", "+31612345678", "Anna", "canal"] {
            XCTAssertFalse(all.contains(secret), secret)
        }
        XCTAssertFalse(r.transport.requests.contains { $0.url.absoluteString.contains("boat") }, "the query goes in the body")
    }
}
