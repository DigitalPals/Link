import Foundation
import XCTest
@testable import LinkKit

// Deleting recent calls and texts: the requests, folded rows, the event stream's `deleted`
// event, and what this phone keeps hidden when the server can't (yet) delete.

private let anna = "+31612345678"
private let bram = "+31201234567"
private let amsterdam = TimeZone(identifier: "Europe/Amsterdam")!
private let notFound = #"{"error":{"code":"not_found","message":"endpoint not found"}}"#

private func callId(_ n: Int) -> String { String(format: "00000000-0000-4000-8000-%012ld", n) }
private func smsId(_ n: Int) -> String { String(format: "00000000-0000-4000-9000-%012ld", n) }

private func call(_ n: Int, number: String = anna, outcome: String = "missed", started: String) -> HistoryEntry {
    HistoryEntry(
        callId: callId(n), direction: "inbound", outcome: outcome, remote: RemoteParty(number: number, presentation: "allowed"),
        startedAt: started, endedAt: started
    )
}

private func sms(_ n: Int, peer: String = anna, created: String, direction: String = "inbound") -> SMSMessage {
    SMSMessage(
        messageId: smsId(n), direction: direction, status: direction == "inbound" ? "received" : "sent", peer: peer,
        body: "Text \(n)", createdAt: created, updatedAt: created
    )
}

private func json<T: Encodable>(_ value: T) -> String { String(decoding: try! LinkJSON.encode(value), as: UTF8.self) }
private func history(_ entries: [HistoryEntry]) -> String { json(HistoryResponse(entries: entries)) }
private func page(_ messages: [SMSMessage]) -> String { json(SMSMessagesResponse(status: "ready", messages: messages)) }

/// Three calls from Anna in a row today (one folded row), one from Bram before them.
private let calls = [
    call(3, started: "2026-12-10T20:03:00Z"),
    call(2, started: "2026-12-10T20:02:00Z"),
    call(1, started: "2026-12-10T20:01:00Z"),
    call(0, number: bram, outcome: "answered", started: "2026-12-10T19:00:00Z"),
]

final class DeleteWireTests: XCTestCase {
    func testRequestsAreExactlyTheContractsJSON() throws {
        XCTAssertEqual(
            json(HistoryDeleteRequest(callIds: [callId(1), callId(2)])),
            #"{"call_ids":["00000000-0000-4000-8000-000000000001","00000000-0000-4000-8000-000000000002"]}"#
        )
        XCTAssertEqual(json(SMSDeleteRequest(messageIds: [smsId(7)])), #"{"message_ids":["00000000-0000-4000-9000-000000000007"]}"#)
        XCTAssertEqual(json(SMSDeleteRequest(peer: anna)), #"{"peer":"+31612345678"}"#, "exactly one of the two, never null")
        XCTAssertEqual(json(SMSDeleteRequest(peer: "Odido")), #"{"peer":"Odido"}"#)
        XCTAssertEqual(HistoryDeleteRequest.maxIds, 200)
        XCTAssertEqual(SMSDeleteRequest.maxIds, 500)
    }

    func testTheStreamDecodesDeletedAndSkipsWhatItDoesntKnow() {
        let history = SSEEvent(id: "4", event: "deleted", data: #"{"kind":"history","ids":["\#(callId(1))"]}"#)
        XCTAssertEqual(LinkEvent.decode(history), .deleted(DeletedEvent(kind: "history", ids: [callId(1)])))
        let texts = LinkEvent.decode(SSEEvent(id: nil, event: "deleted", data: #"{"kind":"sms","ids":["a","b"],"later":1}"#))
        XCTAssertEqual(texts, .deleted(DeletedEvent(kind: "sms", ids: ["a", "b"])), "fields it doesn't know are ignored")
        if case .deleted(let d)? = texts { XCTAssertEqual(d.kindValue, .sms) }
        XCTAssertEqual(DeletedEvent(kind: "voicemail", ids: []).kindValue, .unknown)
        XCTAssertNil(LinkEvent.decode(SSEEvent(id: nil, event: "deleted", data: "{}")))

        // An event this build doesn't know (a newer server) is skipped, and the stream goes on.
        var parser = SSEParser()
        var decoded: [LinkEvent] = []
        for line in ["event: archived", #"data: {"kind":"sms"}"#, "", "event: favourites", #"data: {"version":3}"#, ""] {
            if let e = parser.feed(line), let d = LinkEvent.decode(e) { decoded.append(d) }
        }
        XCTAssertEqual(decoded, [.favourites(FavouritesEvent(version: 3))])
    }

    func testAFoldedRowDeletesEveryCallItStandsFor() {
        let cal = RecentsCalendar(timeZone: amsterdam, today: date("2026-12-10T21:00:00Z"))
        let rows = RecentsRules.sections(calls, selfDeviceId: nil, seenUpTo: nil, calendar: cal, missedOnly: false, fold: true).flatMap(\.rows)
        XCTAssertEqual(rows.map(\.titleWithCount), ["06 1234 5678 (3)", "020 123 4567"])
        XCTAssertEqual(rows[0].callIds, [callId(3), callId(2), callId(1)])
        XCTAssertEqual(rows[1].callIds, [callId(0)])
    }

    func testABubbleOffersDeleteOnlyForWhatCanBeDeleted() {
        XCTAssertTrue(SMSBubble(id: smsId(1), outgoing: false, body: "x", status: "21:04").deletable)
        XCTAssertTrue(SMSBubble(id: smsId(2), outgoing: true, body: "x", status: "", actions: [.checkNow]).deletable)
        XCTAssertTrue(SMSBubble(id: "pending:a", outgoing: true, body: "x", status: "", actions: [.tryAgain, .delete]).deletable)
        XCTAssertFalse(SMSBubble(id: "pending:b", outgoing: true, body: "x", status: "Sending…", busy: true).deletable)
        XCTAssertFalse(SMSBubble(id: "pending:c", outgoing: true, body: "x", status: "", actions: [.checkNow]).deletable)
    }
}

@MainActor
final class DeleteModelTests: XCTestCase {
    func deletes(_ r: ModelRig, _ path: String) -> [String] {
        r.transport.requests.filter { $0.method == "POST" && $0.url.path == path }.map { String(decoding: $0.body ?? Data(), as: UTF8.self) }
    }

    func loaded(_ entries: [HistoryEntry] = calls) async -> ModelRig {
        let r = ModelRig(enrolled: true)
        r.transport.answer("GET /v1/history", body: history(entries))
        await r.model.refreshRecents()
        return r
    }

    // MARK: Recents

    func testDeletingARowGoesAtOnceAndToTheServer() async throws {
        let r = await loaded()
        let headers = r.transport.requests.count
        r.transport.answer("POST /v1/history/delete", status: 204)
        r.model.deleteCalls([callId(3), callId(2), callId(1)])
        XCTAssertEqual(r.model.recents.entries.map(\.callId), [callId(0)], "gone before the server answers")
        XCTAssertEqual(r.cache.load()?.entries.map(\.callId), [callId(0)], "and from the saved recents")
        await r.settle()
        XCTAssertEqual(deletes(r, "/v1/history/delete"), [#"{"call_ids":["\#(callId(3))","\#(callId(2))","\#(callId(1))"]}"#])
        let sent = try XCTUnwrap(r.transport.requests.dropFirst(headers).first)
        XCTAssertEqual(sent.headers["Authorization"], "Bearer lnkd_test_token")
        XCTAssertEqual(sent.headers["Content-Type"], "application/json")
        XCTAssertTrue(r.model.deletions.items.pendingCalls.isEmpty)

        // A list the server made before it deleted them doesn't bring them back.
        r.transport.answer("GET /v1/history", body: history(calls))
        await r.model.refreshRecents()
        XCTAssertEqual(r.model.recents.entries.map(\.callId), [callId(0)])
        // Once the server no longer lists them, there's nothing left to hide.
        r.transport.answer("GET /v1/history", body: history([calls[3]]))
        await r.model.refreshRecents()
        XCTAssertEqual(r.model.deletions.items, DeletedItems())
        XCTAssertNil(r.deleted.load(), "nothing kept")
    }

    func testOnlyCallsInRecentsAreDeletedEachOnce() async {
        let r = await loaded()
        r.transport.answer("POST /v1/history/delete", status: 204)
        r.model.deleteCalls([callId(0), callId(0), callId(99)])
        await r.settle()
        XCTAssertEqual(deletes(r, "/v1/history/delete"), [#"{"call_ids":["\#(callId(0))"]}"#])
        r.model.deleteCalls([callId(99)])
        await r.settle()
        XCTAssertEqual(deletes(r, "/v1/history/delete").count, 1, "nothing to delete: no request")
    }

    func testAServerFromBeforeDeletingHidesThemOnThisPhone() async {
        let r = await loaded()
        r.transport.answer("POST /v1/history/delete", status: 404, body: notFound)
        r.model.deleteCalls([callId(0)])
        await r.settle()
        XCTAssertEqual(r.model.deletions.items.hiddenCalls, [callId(0)])
        XCTAssertTrue(r.model.deletions.items.pendingCalls.isEmpty, "not asked again")
        XCTAssertEqual(r.deleted.load()?.hiddenCalls, [callId(0)], "kept for the next launch")

        // The server still lists it: it stays hidden, also after a relaunch.
        r.transport.answer("GET /v1/history", body: history(calls))
        await r.model.refreshRecents()
        XCTAssertEqual(r.model.recents.entries.map(\.callId), [callId(3), callId(2), callId(1)])
        XCTAssertEqual(deletes(r, "/v1/history/delete").count, 1)

        let again = ModelRig(enrolled: true, deleted: r.deleted.load(), history: HistoryResponse(entries: calls))
        XCTAssertEqual(again.model.recents.entries.map(\.callId), [callId(3), callId(2), callId(1)], "hidden from the saved recents too")

        // A 405 (a server that knows the path but not POST) is the same.
        let other = await loaded()
        other.transport.answer("POST /v1/history/delete", status: 405, body: #"{"error":{"code":"method_not_allowed","message":"x"}}"#)
        other.model.deleteCalls([callId(1)])
        await other.settle()
        XCTAssertEqual(other.model.deletions.items.hiddenCalls, [callId(1)])
    }

    func testNotReachedItWaitsAndGoesBeforeTheNextLoad() async {
        let r = await loaded()
        r.transport.fail("POST /v1/history/delete", TransportError.unreachable("offline"))
        r.model.deleteCalls([callId(0)])
        await r.settle()
        XCTAssertEqual(r.model.deletions.items.pendingCalls, [callId(0)])
        XCTAssertEqual(r.deleted.load()?.pendingCalls, [callId(0)])
        XCTAssertFalse(r.model.recents.entries.contains { $0.callId == callId(0) }, "hidden meanwhile")

        // A server error is "later" too.
        r.transport.answer("POST /v1/history/delete", status: 503, body: #"{"error":{"code":"unavailable","message":"x"}}"#)
        r.transport.answer("GET /v1/history", body: history(calls))
        await r.model.refreshRecents()
        XCTAssertEqual(r.model.deletions.items.pendingCalls, [callId(0)])
        XCTAssertFalse(r.model.recents.entries.contains { $0.callId == callId(0) }, "a load doesn't bring it back")

        // Back online: the next load (Link coming to the foreground) sends it first.
        let before = r.transport.requests.count
        r.transport.answer("POST /v1/history/delete", status: 204)
        r.transport.answer("GET /v1/history", body: history(Array(calls.prefix(3))))
        await r.model.refreshRecents()
        XCTAssertEqual(r.transport.requests.dropFirst(before).map { "\($0.method) \($0.url.path)" }, ["POST /v1/history/delete", "GET /v1/history"])
        XCTAssertEqual(r.model.deletions.items, DeletedItems())
        XCTAssertEqual(r.model.recents.entries.count, 3)

        // A relaunch with a delete still waiting sends it too.
        let waiting = DeletedItems.with(pendingCalls: [callId(2)])
        let relaunched = ModelRig(enrolled: true, deleted: waiting, history: HistoryResponse(entries: calls))
        XCTAssertEqual(relaunched.model.recents.entries.count, 3)
        relaunched.transport.answer("POST /v1/history/delete", status: 204)
        relaunched.transport.answer("GET /v1/history", body: history(calls))
        await relaunched.model.refreshRecents()
        XCTAssertEqual(deletes(relaunched, "/v1/history/delete"), [#"{"call_ids":["\#(callId(2))"]}"#])
    }

    func testUnauthorizedSignsOutAndSignOutForgetsDeletes() async {
        let r = await loaded()
        r.transport.answer("POST /v1/history/delete", status: 401, body: #"{"error":{"code":"unauthorized","message":"x"}}"#)
        r.model.deleteCalls([callId(0)])
        await r.settle()
        XCTAssertFalse(r.model.enrolled)
        XCTAssertEqual(r.model.deletions.items, DeletedItems())
        XCTAssertNil(r.deleted.load())

        let out = await loaded()
        out.transport.fail("POST /v1/history/delete", TransportError.unreachable("offline"))
        out.model.deleteCalls([callId(0)])
        await out.settle()
        out.model.signOutHere()
        XCTAssertNil(out.deleted.load())
    }

    func testManyCallsGoInRequestsOfTwoHundred() async throws {
        let many = (0..<230).map { call($0, number: "+3161234\(String(format: "%04d", $0))", started: "2026-12-10T10:00:00Z") }
        let r = ModelRig(enrolled: true, deleted: DeletedItems.with(pendingCalls: many.map(\.callId)))
        r.transport.answer("POST /v1/history/delete", status: 204)
        r.transport.answer("POST /v1/history/delete", status: 204)
        r.transport.answer("GET /v1/history", body: history([]))
        await r.model.refreshRecents()
        let bodies = r.transport.requests.filter { $0.url.path == "/v1/history/delete" }.compactMap(\.body)
        let sent = try bodies.map { try LinkJSON.decode(HistoryDeleteRequest.self, from: $0).callIds.count }
        XCTAssertEqual(sent, [200, 30])
    }

    // MARK: Messages

    func inbox(_ messages: [SMSMessage]) async -> ModelRig {
        let r = ModelRig(enrolled: true)
        r.transport.answer("GET /v1/sms/messages", body: page(messages))
        await r.model.sms.reload()
        return r
    }

    let texts = [
        sms(1, created: "2026-12-10T20:01:00Z"),
        sms(2, created: "2026-12-10T20:02:00Z", direction: "outbound"),
        sms(3, peer: bram, created: "2026-12-10T20:03:00Z"),
    ]

    func testDeletingAConversationSendsTheIdsItShows() async {
        let r = await inbox(Array(texts.prefix(1)))
        // Two new texts after the first load: unread.
        r.model.sms.apply(sms(4, created: "2026-12-10T21:00:00Z"))
        r.model.sms.apply(sms(5, peer: bram, created: "2026-12-10T21:01:00Z"))
        r.model.sms.apply(texts[1])
        XCTAssertEqual(r.model.sms.unreadCount, 2)
        let cal = SMSCalendar(timeZone: amsterdam, today: date("2026-12-10T21:30:00Z"))
        XCTAssertEqual(r.model.sms.conversations(calendar: cal).map(\.peer), [bram, anna])

        r.transport.answer("POST /v1/sms/delete", status: 204)
        r.model.sms.deleteConversation(peer: anna)
        XCTAssertEqual(r.model.sms.conversations(calendar: cal).map(\.peer), [bram], "gone at once")
        XCTAssertEqual(r.model.sms.unreadCount, 1, "its unread text no longer counts")
        await r.settle()
        XCTAssertEqual(
            deletes(r, "/v1/sms/delete"), [#"{"message_ids":["\#(smsId(4))","\#(smsId(2))","\#(smsId(1))"]}"#],
            "the messages it showed, newest first; never the number"
        )
        XCTAssertEqual(r.model.deletions.items.hiddenMessages, [smsId(4), smsId(2), smsId(1)])
        XCTAssertTrue(r.model.deletions.items.hiddenConversations.isEmpty)

        // A late event for a deleted text doesn't bring it back; a new one shows.
        r.model.sms.apply(sms(1, created: "2026-12-10T20:01:00Z"))
        XCTAssertNil(r.model.sms.entries[smsId(1)])
        r.model.sms.apply(sms(6, created: "2026-12-10T21:10:00Z"))
        XCTAssertNotNil(r.model.sms.entries[smsId(6)], "a text after the delete is new")
    }

    func testDeletingAConversationTakesItsUnsentTextsNotOnesOnTheirWay() async {
        let r = await inbox(texts)
        r.transport.answer("POST /v1/sms/messages", status: 422, body: #"{"error":{"code":"number_premium_blocked","message":"x"}}"#)
        r.model.sms.send(to: anna, body: "Refused")
        await r.settle()
        XCTAssertEqual(r.model.sms.pending.count, 1)
        let gate = Gate()
        r.transport.hold("POST /v1/sms/messages", until: gate)
        r.transport.answer("POST /v1/sms/messages", status: 503, body: #"{"error":{"code":"unavailable","message":"x"}}"#)
        r.model.sms.send(to: anna, body: "On its way")
        r.transport.answer("POST /v1/sms/delete", status: 204)
        r.model.sms.deleteConversation(peer: anna)
        XCTAssertEqual(r.model.sms.pending.map(\.body), ["On its way"])
        gate.release()
        await r.settle()

        // Only refused sends: nothing to ask the server.
        let unsent = await inbox([])
        unsent.transport.answer("POST /v1/sms/messages", status: 422, body: #"{"error":{"code":"number_premium_blocked","message":"x"}}"#)
        unsent.model.sms.send(to: anna, body: "Refused")
        await unsent.settle()
        unsent.model.sms.deleteConversation(peer: anna)
        await unsent.settle()
        XCTAssertTrue(unsent.model.sms.pending.isEmpty)
        XCTAssertTrue(deletes(unsent, "/v1/sms/delete").isEmpty)
    }

    func testDeletingOneMessageFromItsBubble() async {
        let r = await inbox(texts)
        r.transport.answer("POST /v1/sms/delete", status: 204)
        r.model.sms.perform(.delete, on: smsId(2))
        XCTAssertNil(r.model.sms.entries[smsId(2)])
        XCTAssertNotNil(r.model.sms.entries[smsId(1)], "the rest of the conversation stays")
        await r.settle()
        XCTAssertEqual(deletes(r, "/v1/sms/delete"), [#"{"message_ids":["\#(smsId(2))"]}"#])

        // A refused send's Delete stays on the phone: it was never on the server.
        r.transport.answer("POST /v1/sms/messages", status: 422, body: #"{"error":{"code":"number_premium_blocked","message":"x"}}"#)
        r.model.sms.send(to: anna, body: "Refused")
        await r.settle()
        r.model.sms.perform(.delete, on: r.model.sms.pending[0].bubbleId)
        await r.settle()
        XCTAssertTrue(r.model.sms.pending.isEmpty)
        XCTAssertEqual(deletes(r, "/v1/sms/delete").count, 1)
    }

    func testTextsOnAServerFromBeforeDeletingStayHiddenHere() async {
        let r = await inbox(texts)
        r.transport.answer("POST /v1/sms/delete", status: 404, body: notFound)
        r.transport.answer("POST /v1/sms/delete", status: 404, body: notFound)
        r.model.sms.perform(.delete, on: smsId(3))
        r.model.sms.deleteConversation(peer: anna)
        await r.settle()
        XCTAssertEqual(r.model.deletions.items.hiddenMessages, [smsId(3), smsId(2), smsId(1)])
        XCTAssertTrue(r.model.deletions.items.hiddenConversations.isEmpty)
        XCTAssertTrue(r.model.deletions.items.pendingMessages.isEmpty)

        // Relaunched, the first load still gets them from the server: they stay hidden.
        let again = ModelRig(enrolled: true, deleted: r.deleted.load())
        again.transport.answer("GET /v1/sms/messages", body: page(texts))
        await again.model.sms.reload()
        XCTAssertTrue(again.model.sms.entries.isEmpty)
        XCTAssertEqual(again.model.deletions.items, r.model.deletions.items, "still listed: still hidden")
        XCTAssertTrue(deletes(again, "/v1/sms/delete").isEmpty, "not asked again")

        // Once the server no longer has them, a first load forgets them.
        let later = ModelRig(enrolled: true, deleted: r.deleted.load())
        later.transport.answer("GET /v1/sms/messages", body: page([]))
        await later.model.sms.reload()
        XCTAssertEqual(later.model.deletions.items, DeletedItems())
    }

    func testTextDeletesNotReachedGoBeforeTheNextLoad() async {
        let r = await inbox(texts)
        r.transport.fail("POST /v1/sms/delete", TransportError.unreachable("offline"))
        r.model.sms.deleteConversation(peer: bram)
        await r.settle()
        XCTAssertEqual(r.model.deletions.items.pendingMessages, [smsId(3)])
        XCTAssertTrue(r.model.deletions.items.pendingConversations.isEmpty, "kept as ids, not as the number")

        let before = r.transport.requests.count
        r.transport.answer("POST /v1/sms/delete", status: 204)
        r.transport.answer("GET /v1/sms/messages", body: page(texts))
        await r.model.sms.reload()
        XCTAssertEqual(r.transport.requests.dropFirst(before).map { "\($0.method) \($0.url.path)" }, ["POST /v1/sms/delete", "GET /v1/sms/messages"])
        XCTAssertEqual(deletes(r, "/v1/sms/delete").last, #"{"message_ids":["\#(smsId(3))"]}"#)
        XCTAssertNil(r.model.sms.entries[smsId(3)], "a list made before the delete doesn't bring it back")
        XCTAssertTrue(r.model.deletions.items.pendingMessages.isEmpty)
    }

    /// The delete of a conversation waits (offline) while Bram texts again: when it's sent
    /// at last it takes only what the conversation showed, so the new text stays, here and
    /// on the server.
    func testADeleteSentLateLeavesTextsThatCameAfterIt() async {
        let r = await inbox(texts)
        r.transport.fail("POST /v1/sms/delete", TransportError.unreachable("offline"))
        r.model.sms.deleteConversation(peer: bram)
        await r.settle()
        let fresh = sms(7, peer: bram, created: "2026-12-10T20:00:00Z")
        r.model.sms.apply(fresh)
        XCTAssertNotNil(r.model.sms.entries[fresh.messageId], "a new text shows, also with an earlier time on it")

        // Relaunched: the delete waiting in the file goes as the same ids.
        let again = ModelRig(enrolled: true, deleted: r.deleted.load())
        again.transport.answer("POST /v1/sms/delete", status: 204)
        again.transport.answer("GET /v1/sms/messages", body: page([fresh] + texts.prefix(2)))
        await again.model.sms.reload()
        XCTAssertEqual(deletes(again, "/v1/sms/delete"), [#"{"message_ids":["\#(smsId(3))"]}"#])
        XCTAssertNotNil(again.model.sms.entries[fresh.messageId])
        XCTAssertEqual(again.model.sms.entries.count, 3)
    }

    func testABigConversationGoesInRequestsOfFiveHundred() async throws {
        let many = (0..<620).map { sms($0, created: Timestamp.format(Date(timeIntervalSince1970: 1_796_900_000 + Double($0)))) }
        let r = ModelRig(enrolled: true)
        for chunk in Array(many.reversed()).chunked(200) {
            r.transport.answer("GET /v1/sms/messages", body: json(SMSMessagesResponse(status: "ready", messages: chunk, nextBefore: chunk.count == 200 ? "c\(chunk[199].messageId)" : nil)))
        }
        await r.model.sms.reload()
        XCTAssertEqual(r.model.sms.entries.count, 620)
        r.transport.answer("POST /v1/sms/delete", status: 204)
        r.transport.answer("POST /v1/sms/delete", status: 204)
        r.model.sms.deleteConversation(peer: anna)
        await r.settle()
        let bodies = r.transport.requests.filter { $0.url.path == "/v1/sms/delete" }.compactMap(\.body)
        let sent = try bodies.map { try LinkJSON.decode(SMSDeleteRequest.self, from: $0) }
        XCTAssertEqual(sent.map { $0.messageIds?.count }, [500, 120])
        XCTAssertTrue(sent.allSatisfy { $0.peer == nil })
        XCTAssertEqual(Set(sent.flatMap { $0.messageIds ?? [] }), Set(many.map(\.messageId)))
        XCTAssertEqual(r.model.deletions.items.hiddenMessages.count, 620, "every one kept until the server no longer lists it")
    }

    /// A file from an earlier version can hold a conversation deleted by number and not sent
    /// yet. Sent now, it could take texts that came after it: it stays on this phone only,
    /// hiding what it hid, and is never sent.
    func testAConversationAnEarlierVersionDeletedByNumberStaysHiddenHereOnly() async {
        var file = DeletedItems()
        file.pendingConversations = [DeletedConversation(peer: anna, upTo: date("2026-12-10T20:02:00Z"))]
        let r = ModelRig(enrolled: true, deleted: file)
        XCTAssertTrue(r.model.deletions.items.pendingConversations.isEmpty)
        XCTAssertEqual(r.model.deletions.items.hiddenConversations, file.pendingConversations)
        XCTAssertEqual(r.deleted.load()?.hiddenConversations, file.pendingConversations, "and the file says so")
        XCTAssertTrue(r.deleted.load()?.pendingConversations.isEmpty ?? false)

        let fresh = sms(8, created: "2026-12-10T20:30:00Z")
        r.transport.answer("GET /v1/sms/messages", body: page([fresh] + texts))
        await r.model.sms.reload()
        await r.settle()
        XCTAssertTrue(deletes(r, "/v1/sms/delete").isEmpty, "never sent by number")
        XCTAssertEqual(Set(r.model.sms.entries.keys), [smsId(8), smsId(3)], "hidden up to its cut; the newer text shows")

        // Once the server no longer has a message up to the cut, it's forgotten.
        r.transport.answer("GET /v1/sms/messages", body: page([fresh, texts[2]]))
        await r.model.sms.reload(resync: true)
        XCTAssertEqual(r.model.deletions.items, DeletedItems())
    }

    // MARK: The event stream

    func testTheStreamsDeletedEventDropsThemAtOnce() async {
        let r = await loaded()
        r.transport.answer("GET /v1/sms/messages", body: page(texts))
        await r.model.sms.reload()
        r.model.sms.apply(sms(9, created: "2026-12-11T09:00:00Z"))
        XCTAssertEqual(r.model.sms.unreadCount, 1)

        r.model.deleted(DeletedEvent(kind: "history", ids: [callId(3), callId(2)]))
        XCTAssertEqual(r.model.recents.entries.map(\.callId), [callId(1), callId(0)])
        XCTAssertEqual(r.cache.load()?.entries.count, 2)
        r.model.deleted(DeletedEvent(kind: "sms", ids: [smsId(9), smsId(3)]))
        XCTAssertEqual(Set(r.model.sms.entries.keys), [smsId(1), smsId(2)])
        XCTAssertEqual(r.model.sms.unreadCount, 0)
        r.model.deleted(DeletedEvent(kind: "voicemail", ids: [smsId(1)]))
        XCTAssertEqual(r.model.sms.entries.count, 2, "a kind it doesn't know changes nothing")
        await r.settle()
        XCTAssertTrue(deletes(r, "/v1/history/delete").isEmpty, "another phone deleted them: nothing to send")

        // A load already on its way doesn't bring them back.
        r.transport.answer("GET /v1/history", body: history(calls))
        await r.model.refreshRecents()
        XCTAssertEqual(r.model.recents.entries.map(\.callId), [callId(1), callId(0)])
    }

    func testTheEngineForwardsDeletedEvents() async {
        let r = EngineRig()
        r.engine.setForeground(true)
        await r.settle()
        let event = DeletedEvent(kind: "sms", ids: [smsId(1)])
        r.backend.emit(.deleted(event))
        await r.settle()
        XCTAssertEqual(r.listener.deletedEvents, [event])
    }

    func testNoNumberOrTextInTheLog() async {
        final class Lines: @unchecked Sendable {
            let lock = NSLock()
            var all: [String] = []
            func add(_ s: String) { lock.withLock { all.append(s) } }
        }
        let lines = Lines()
        let transport = FakeTransport()
        let model = SMSModel(local: MemoryLocalState(), now: { date("2026-12-10T21:04:05Z") }, log: { lines.add($0) })
        let api = LinkAPI(baseURL: URL(string: "https://10.42.0.40:8443/")!, transport: transport) { "t" }
        model.api = { api }
        transport.answer("GET /v1/sms/messages", body: page(texts))
        await model.reload()
        transport.fail("POST /v1/sms/delete", TransportError.unreachable("down"))
        model.deleteConversation(peer: anna)
        await model.settle()
        transport.answer("POST /v1/sms/delete", status: 404, body: notFound)
        transport.answer("GET /v1/sms/messages", body: page(texts))
        await model.reload()
        model.removed([smsId(3)])
        XCTAssertTrue(lines.all.contains { $0.contains("sms delete conversation") })
        for line in lines.all {
            XCTAssertFalse(line.contains("612345678"), line)
            XCTAssertFalse(line.contains("Text "), line)
        }
    }
}

extension DeletedItems {
    static func with(pendingCalls: [String]) -> DeletedItems {
        var items = DeletedItems()
        items.pendingCalls = pendingCalls
        return items
    }
}
