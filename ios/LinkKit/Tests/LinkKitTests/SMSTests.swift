import Foundation
import XCTest
@testable import LinkKit

// MARK: - Sample messages

/// ModelRig's enrolled phone.
private let selfId = "9b1e4c2a-5d3f-4a6b-8c7d-1e2f3a4b5c6d"
private let thisPhone = HandledBy(deviceId: selfId, name: "iPhone")
private let fold = HandledBy(deviceId: "c4d5e6f7-0a1b-4c2d-8e3f-4a5b6c7d8e9f", name: "Galaxy Z Fold8")
private let amsterdam = TimeZone(identifier: "Europe/Amsterdam")!
/// Thursday 10 December 2026, 21:30 in Amsterdam.
private let calendar = SMSCalendar(timeZone: amsterdam, today: date("2026-12-10T20:30:00Z"))

private func smsId(_ n: Int) -> String { String(format: "00000000-0000-4000-8000-%012ld", n) }

private func sms(
    _ n: Int, _ direction: String = "inbound", status: String? = nil, peer: String = "+31612345678", body: String = "Hi",
    by: HandledBy? = nil, created: String = "2026-12-10T20:00:00Z", updated: String? = nil
) -> SMSMessage {
    SMSMessage(
        messageId: smsId(n), direction: direction, status: status ?? (direction == "inbound" ? "received" : "sent"),
        peer: peer, body: body, sentBy: by, createdAt: created, updatedAt: updated ?? created
    )
}

private func json<T: Encodable>(_ value: T) -> String { String(decoding: try! LinkJSON.encode(value), as: UTF8.self) }

private func page(_ messages: [SMSMessage], status: String = "ready", next: String? = nil, maxChars: Int = 70) -> String {
    json(SMSMessagesResponse(status: status, limits: SMSLimits(maxChars: maxChars), messages: messages, nextBefore: next))
}

private func one(_ m: SMSMessage) -> String { json(SMSMessageResponse(message: m)) }

private func error(_ code: String, retryAfter: Int? = nil) -> String {
    retryAfter.map { #"{"error":{"code":"\#(code)","message":"x","retry_after_s":\#($0)}}"# } ?? #"{"error":{"code":"\#(code)","message":"x"}}"#
}

private func bubbles(_ items: [SMSThreadItem]) -> [SMSBubble] {
    items.compactMap { if case .bubble(let b) = $0 { b } else { nil } }
}

// MARK: - Rules

final class SMSRulesTests: XCTestCase {
    struct Vector: Decodable {
        var `in`: String
        var want: String
        var error: String
    }

    /// Every vector the Go tests and the Android app run.
    func testBodyRulesMatchTheServer() throws {
        let vectors = try JSONDecoder().decode([Vector].self, from: try Repo.data("server/callsvc/contract/testdata/sms_body_rules.json"))
        XCTAssertGreaterThan(vectors.count, 10)
        for v in vectors {
            let (body, refusal) = SMSRules.validate(v.in)
            XCTAssertEqual(refusal?.rawValue ?? "", v.error, "error for \(v.in.debugDescription)")
            XCTAssertEqual(body ?? "", v.want, "body for \(v.in.debugDescription)")
        }
    }

    func testComposerCountsAndSays() {
        let ok = SMSRules.check("On my way!")
        XCTAssertEqual(ok.counter, "10/70")
        XCTAssertNil(ok.error)
        XCTAssertTrue(ok.ok)

        let crlf = SMSRules.check("a\r\nb")
        XCTAssertEqual(crlf.body, "a\nb")
        XCTAssertEqual(crlf.count, 3, "a line break counts once, as the server counts it")

        let euro = SMSRules.check("Kost €5,50 – café")
        XCTAssertEqual(euro.count, 17)
        XCTAssertTrue(euro.ok)

        let long = SMSRules.check(String(repeating: "x", count: 74))
        XCTAssertEqual(long.refusal, .tooLong)
        XCTAssertEqual(long.error, "Too long for one SMS: 74 of 70 characters.")
        XCTAssertEqual(long.counter, "74/70")

        let emoji = SMSRules.check("Hi 😀")
        XCTAssertEqual(emoji.refusal, .unsupportedChars)
        XCTAssertEqual(emoji.error, "Emoji and some symbols can't be sent by SMS.")

        let empty = SMSRules.check(" \n ")
        XCTAssertEqual(empty.refusal, .empty)
        XCTAssertNil(empty.error, "an empty body only turns Send off")

        let limited = SMSRules.check("12345678901", limits: SMSLimits(maxChars: 10))
        XCTAssertEqual(limited.error, "Too long for one SMS: 11 of 10 characters.", "the list response's limit wins")
    }

    func testRecipientsInTextingWords() {
        XCTAssertEqual(SMSRules.recipientMessage(.emergency), "Emergency numbers can't be texted from Link.")
        XCTAssertEqual(SMSRules.recipientMessage(.premium), "Premium-rate numbers can't be texted from Link.")
        XCTAssertEqual(SMSRules.recipientMessage(.international), "Only Dutch numbers are supported.")
        XCTAssertEqual(SMSRules.recipientMessage(.notAllowed), "This number can't be texted from Link.")
        XCTAssertEqual(SMSRules.recipientMessage(.invalid), "That isn't a phone number.")

        XCTAssertNil(SMSRules.replyBlock(peer: "+31612345678"))
        XCTAssertEqual(SMSRules.recipient("12 33"), .refused(.notAllowed))
        XCTAssertEqual(SMSRules.replyBlock(peer: "1233"), "This number can't be texted from Link.")
        XCTAssertEqual(NumberRules.normalizeOutbound("1233"), .allowed(e164: "1233"))
        XCTAssertEqual(SMSRules.replyBlock(peer: "Odido"), "You can't reply to Odido.")
        XCTAssertEqual(SMSRules.replyBlock(peer: "DigiD"), "You can't reply to DigiD.")
        XCTAssertEqual(SMSRules.replyBlock(peer: "+447911123456"), "Only Dutch numbers are supported.")
        XCTAssertEqual(SMSRules.replyBlock(peer: "1234"), "This number can't be texted from Link.")

        XCTAssertEqual(SMSRules.title(peer: "+31612345678"), "06 1234 5678")
        XCTAssertEqual(SMSRules.title(peer: "+31201234567"), "020 123 4567")
        XCTAssertEqual(SMSRules.title(peer: "Odido"), "Odido")
        XCTAssertEqual(SMSRules.subtitle(peer: "+31612345678"), "Mobile")
        XCTAssertEqual(SMSRules.subtitle(peer: "+31201234567"), "Landline")
        XCTAssertNil(SMSRules.subtitle(peer: "Odido"))
        XCTAssertTrue(SMSRules.callable(peer: "+31612345678"))
        XCTAssertFalse(SMSRules.callable(peer: "Odido"))
        XCTAssertFalse(SMSRules.callable(peer: "+447911123456"))
    }

    func testRefusalReasons() {
        func reason(_ status: Int, _ code: String, retry: Int? = nil, onSend: Bool = true) -> String {
            SMSRules.reason(APIError(httpStatus: status, code: code, retryAfterS: retry), body: String(repeating: "x", count: 71), onSend: onSend)
        }
        XCTAssertEqual(reason(503, "sms_unavailable"), "Couldn't reach the Pixel.")
        XCTAssertEqual(reason(503, "sms_unsupported"), "The Pixel can't send SMS.")
        XCTAssertEqual(reason(429, "rate_limited", retry: 30), "Too many messages in a short time. Try again in 30 s.")
        XCTAssertEqual(reason(403, "device_disabled"), "This phone is paused on the server.")
        XCTAssertEqual(reason(409, "sms_reconcile_required"), "An earlier try with the same text is still being checked. Try again in a moment.")
        XCTAssertEqual(reason(409, "sms_reconcile_required", onSend: false), "Still checking with the Pixel. Try again in a moment.")
        XCTAssertEqual(reason(409, "sms_already_sent"), "An earlier try with the same text was sent after all.")
        XCTAssertEqual(reason(422, "number_premium_blocked"), "Premium-rate numbers can't be texted from Link.")
        XCTAssertEqual(reason(422, "sms_body_too_long"), "Too long for one SMS: 71 of 70 characters.")
        XCTAssertEqual(reason(422, "sms_body_unsupported_chars"), "Emoji and some symbols can't be sent by SMS.")
        XCTAssertEqual(reason(400, "bad_request"), "The server refused it (bad_request).")
    }

    func testBannersAndTheComposer() {
        XCTAssertNil(SMSRules.banner(.ready, offline: false))
        XCTAssertNil(SMSRules.banner(nil, offline: false))
        XCTAssertEqual(SMSRules.banner(.unconfigured, offline: false), "Texts are off or the Pixel isn't set up yet.")
        XCTAssertEqual(SMSRules.banner(.unsupported, offline: false), "The Pixel can't send or receive SMS.")
        XCTAssertEqual(SMSRules.banner(.unavailable, offline: false), "Can't reach the Pixel for SMS right now.")
        XCTAssertEqual(SMSRules.banner(.ready, offline: true), "Can't reach the Link server. At home on Wi-Fi, or Tailscale on?")
        XCTAssertTrue(SMSRules.composerOn(.ready))
        XCTAssertTrue(SMSRules.composerOn(.unavailable))
        XCTAssertTrue(SMSRules.composerOn(nil))
        XCTAssertFalse(SMSRules.composerOn(.unconfigured))
        XCTAssertFalse(SMSRules.composerOn(.unsupported))
        for status in SMSAvailability.allCases {
            XCTAssertFalse(SMSRules.banner(status, offline: false)?.contains("FRITZ") ?? false, status.rawValue)
        }
    }

    func testDates() {
        XCTAssertEqual(calendar.listTime(date("2026-12-10T20:05:00Z")), "21:05")
        XCTAssertEqual(calendar.listTime(date("2026-12-09T20:05:00Z")), "Yesterday")
        XCTAssertEqual(calendar.listTime(date("2026-12-07T20:05:00Z")), "Mon")
        XCTAssertEqual(calendar.listTime(date("2026-12-03T20:05:00Z")), "3 Dec")
        XCTAssertEqual(calendar.listTime(date("2025-12-08T20:05:00Z")), "8 Dec 2025")
        XCTAssertEqual(calendar.header(date("2026-12-10T08:00:00Z")), "Today")
        XCTAssertEqual(calendar.header(date("2026-12-09T08:00:00Z")), "Yesterday")
        XCTAssertEqual(calendar.header(date("2026-12-08T08:00:00Z")), "Tue 8 Dec")
        XCTAssertEqual(calendar.header(date("2025-12-31T08:00:00Z")), "Wed 31 Dec 2025")
    }

    func testConversationList() {
        let entries = [
            sms(1, peer: "+31612345678", body: "Are you free at 17:00?", created: "2026-12-10T19:58:00Z"),
            sms(2, "outbound", peer: "+31612345678", body: "Yes, see you\nat the station.", by: thisPhone, created: "2026-12-10T20:01:00Z"),
            sms(3, peer: "Odido", body: "Je bundel is bijna op.", created: "2026-12-08T09:00:00Z"),
            sms(4, peer: "+31201234567", body: "Uw afspraak is morgen.", created: "2026-12-09T10:00:00Z"),
            sms(5, "outbound", status: "uncertain", peer: "+31651234567", body: "Ok", by: fold, created: "2026-11-30T12:00:00Z"),
            sms(6, peer: "+31301234567", body: "Happy new year", created: "2025-12-31T12:00:00Z"),
        ].map(SMSEntry.init)
        let pending = [SMSPending(key: "k1", to: "+31612345678", body: "On my way!", startedAt: date("2026-12-10T20:25:00Z"), state: .notSent("Couldn't reach the Pixel."))]
        let rows = SMSRules.conversations(
            entries, pending: pending, readUpTo: ["+31612345678": date("2026-12-10T19:00:00Z")],
            baseline: date("2026-12-01T00:00:00Z"), calendar: calendar
        )
        XCTAssertEqual(rows.map(\.title), ["06 1234 5678", "020 123 4567", "Odido", "06 5123 4567", "030 123 4567"])
        XCTAssertEqual(rows.map(\.time), ["21:25", "Yesterday", "Tue", "30 Nov", "31 Dec 2025"])
        XCTAssertEqual(rows.map(\.unread), [1, 1, 1, 0, 0], "older than the first load: never unread")
        XCTAssertEqual(rows.map(\.trouble), [.notSent, nil, nil, .notSure, nil])
        XCTAssertEqual(rows[0].preview, "You: On my way!")
        XCTAssertEqual(rows[3].preview, "You: Ok")
        XCTAssertEqual(rows[0].trouble?.text, "Not sent")
        XCTAssertEqual(rows[3].trouble?.text, "Not sure it was sent")

        // Numbers in the phone's contacts show the name; a sender's name never matches one.
        let names = ContactNames([
            ContactCard(id: "1", name: "Sanne Visser", phones: [ContactPhone("06-12345678", label: "Mobile")]),
            ContactCard(id: "2", name: "Not Odido", phones: [ContactPhone("Odido")]),
        ])
        let named = SMSRules.conversations(entries, pending: [], readUpTo: [:], baseline: nil, calendar: calendar, names: names)
        XCTAssertEqual(named.map(\.title), ["Sanne Visser", "020 123 4567", "Odido", "06 5123 4567", "030 123 4567"])
        XCTAssertEqual(named.map(\.isContact), [true, false, false, false, false])
        XCTAssertEqual(SMSRules.contact(peer: "+31612345678", names: names), ContactMatch(name: "Sanne Visser", label: "Mobile"))
        XCTAssertNil(SMSRules.contact(peer: "Odido", names: names))

        let noPending = SMSRules.conversations(entries, pending: [], readUpTo: [:], baseline: nil, calendar: calendar)
        XCTAssertEqual(noPending[0].preview, "You: Yes, see you at the station.", "one line")
        XCTAssertEqual(noPending.map(\.unread), [0, 0, 0, 0, 0], "nothing is unread before the first load")
    }

    func testThreadBubbles() {
        let peer = "+31612345678"
        let entries = [
            sms(10, peer: peer, body: "Thanks for today", created: "2026-12-09T18:00:00Z"),
            sms(11, peer: peer, body: "Are you free at 17:00?", created: "2026-12-10T19:58:00Z"),
            sms(12, "outbound", peer: peer, body: "Yes, see you at the station.", by: thisPhone, created: "2026-12-10T20:01:00Z"),
            sms(13, "outbound", peer: peer, body: "Running 5 minutes late.", by: fold, created: "2026-12-10T20:10:00Z"),
            sms(14, "outbound", status: "uncertain", peer: peer, body: "On my way!", by: thisPhone, created: "2026-12-10T20:25:00Z"),
            sms(15, "outbound", status: "failed", peer: peer, body: "Bring the tickets", by: thisPhone, created: "2026-12-10T20:27:00Z"),
            sms(16, peer: "Odido", body: "Other conversation", created: "2026-12-10T20:28:00Z"),
        ].map(SMSEntry.init)
        let pending = [
            SMSPending(key: "a", to: peer, body: "One", startedAt: date("2026-12-10T20:28:00Z")),
            SMSPending(key: "b", to: peer, body: "Two", startedAt: date("2026-12-10T20:29:00Z"), state: .unsure),
            SMSPending(key: "c", to: peer, body: "Three", startedAt: date("2026-12-10T20:29:30Z"), state: .notSent("Couldn't reach the Pixel.")),
        ]
        let items = SMSRules.thread(
            peer: peer, entries: entries, pending: pending, notes: [smsId(14): SMSNote(text: SMSRules.stillNotConfirmed)],
            selfDeviceId: selfId, calendar: calendar
        )
        XCTAssertEqual(items.first, .day("Yesterday"))
        XCTAssertEqual(items[2], .day("Today"))
        let b = bubbles(items)
        XCTAssertEqual(b.map(\.body), ["Thanks for today", "Are you free at 17:00?", "Yes, see you at the station.", "Running 5 minutes late.", "On my way!", "Bring the tickets", "One", "Two", "Three"])
        XCTAssertEqual(b.map(\.status), [
            "19:00", "20:58", "21:01 · This phone", "21:10 · Galaxy Z Fold8", "Not sure it was sent", "Not sent",
            "Sending…", "Not sure it was sent", "Not sent · Couldn't reach the Pixel.",
        ])
        XCTAssertEqual(b.map(\.outgoing), [false, false, true, true, true, true, true, true, true])
        XCTAssertEqual(b.map(\.actions), [[], [], [], [], [.checkNow], [.tryAgain], [], [.checkNow], [.tryAgain, .delete]])
        XCTAssertEqual(b.map(\.tone), [.plain, .plain, .plain, .plain, .warn, .error, .plain, .warn, .error])
        XCTAssertEqual(b[4].note, "Still not confirmed. Link checks again shortly.")
        XCTAssertEqual(b[6].busy, true, "Sending… has no buttons and a spinner")
        XCTAssertEqual(b[7].id, "pending:b")
        XCTAssertEqual(SMSAction.allCases.map(\.label), ["Check now", "Try again", "Delete"])
    }

    func testAnAnswerlessSendTakesOnlyItsOwnMessage() {
        let tap = date("2026-12-10T20:25:00Z")
        let p = SMSPending(key: "p", to: "+31612345678", body: "On my way!", startedAt: tap, seenMark: 5, state: .unsure)
        func m(_ n: Int, body: String = "On my way!", by: HandledBy? = thisPhone, created: String = "2026-12-10T20:25:03Z") -> SMSEntry {
            SMSEntry(sms(n, "outbound", body: body, by: by, created: created))
        }
        func claims(_ entries: [SMSEntry], seen: [Int: Int], pending: [SMSPending] = [p], claimed: Set<String> = []) -> [String: String] {
            SMSRules.claims(
                pending, entries: entries, firstSeen: Dictionary(uniqueKeysWithValues: seen.map { (smsId($0.key), $0.value) }),
                selfDeviceId: selfId, claimed: claimed
            )
        }
        XCTAssertEqual(claims([m(1)], seen: [1: 6]), ["p": smsId(1)])
        XCTAssertEqual(claims([m(1)], seen: [1: 5]), [:], "already on this phone when Send was tapped")
        XCTAssertEqual(claims([m(1, created: "2026-12-10T20:22:59Z")], seen: [1: 6]), [:], "created more than 2 minutes before the tap")
        XCTAssertEqual(claims([m(1, created: "2026-12-10T20:23:01Z")], seen: [1: 6]), ["p": smsId(1)], "a server clock a little behind")
        XCTAssertEqual(claims([m(1, by: fold)], seen: [1: 6]), [:], "sent by the other phone")
        XCTAssertEqual(claims([m(1, body: "On my way")], seen: [1: 6]), [:], "another text")
        XCTAssertEqual(claims([m(1)], seen: [1: 6], claimed: [smsId(1)]), [:], "already another send's")
        var refused = p
        refused.state = .notSent("x")
        XCTAssertEqual(claims([m(1)], seen: [1: 6], pending: [refused]), [:], "a refused send sent nothing")
        var running = p
        running.state = .sending
        XCTAssertEqual(claims([m(1)], seen: [1: 6], pending: [running]), ["p": smsId(1)], "the event can come before the answer")

        let q = SMSPending(key: "q", to: p.to, body: p.body, startedAt: tap.addingTimeInterval(5), seenMark: 5, state: .unsure)
        XCTAssertEqual(
            claims([m(2, created: "2026-12-10T20:25:09Z"), m(1)], seen: [1: 6, 2: 7], pending: [q, p]),
            ["p": smsId(1), "q": smsId(2)], "the earlier send takes the earlier message"
        )
        XCTAssertEqual(SMSRules.claims([p], entries: [m(1)], firstSeen: [smsId(1): 6], selfDeviceId: nil, claimed: []), [:])
    }

    func testTheStreamDecodesSMSEvents() throws {
        let m = sms(1, body: "Hoi")
        let event = SSEEvent(id: "9", event: "sms", data: json(m))
        XCTAssertEqual(LinkEvent.decode(event), .sms(m))
        XCTAssertNil(LinkEvent.decode(SSEEvent(id: nil, event: "sms", data: "{}")))
    }
}

// MARK: - Model

@MainActor
final class SMSModelTests: XCTestCase {
    let peer = "+31612345678"
    let uuid = try! NSRegularExpression(pattern: "^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")

    func key(_ r: HTTPRequest) -> String? { r.headers["Idempotency-Key"] }
    func posts(_ r: ModelRig) -> [HTTPRequest] { r.transport.requests.filter { $0.method == "POST" && $0.url.path == "/v1/sms/messages" } }
    func pendingId(_ r: ModelRig) -> String { r.model.sms.pending[0].bubbleId }

    func testFirstLoadReadsPagesThenLaterLoadsMerge() async throws {
        let r = ModelRig(enrolled: true)
        r.transport.answer("GET /v1/sms/messages", body: page([sms(2, created: "2026-12-10T20:02:00Z"), sms(1, created: "2026-12-10T20:01:00Z")], next: "cursor1", maxChars: 70))
        r.transport.answer("GET /v1/sms/messages", body: page([sms(0, created: "2026-12-09T20:00:00Z")]))
        await r.model.sms.reload()
        let first = r.transport.requests.compactMap { URLComponents(url: $0.url, resolvingAgainstBaseURL: false)?.queryItems }
        XCTAssertEqual(first.count, 2)
        XCTAssertEqual(first[0].first { $0.name == "limit" }?.value, "200")
        XCTAssertEqual(first[1].first { $0.name == "before" }?.value, "cursor1")
        XCTAssertEqual(r.model.sms.entries.count, 3)
        XCTAssertEqual(r.model.sms.status, .ready)
        XCTAssertTrue(r.model.sms.loaded)
        XCTAssertEqual(r.model.sms.baseline, date("2026-12-10T20:02:00Z"), "the newest message of the first load")
        XCTAssertEqual(r.local.smsBaseline, date("2026-12-10T20:02:00Z"))
        XCTAssertEqual(r.model.sms.unreadCount, 0)

        r.transport.answer("GET /v1/sms/messages", body: page([sms(3, created: "2026-12-10T20:03:00Z")], status: "unavailable", next: "more"))
        await r.model.sms.reload()
        let later = try XCTUnwrap(URLComponents(url: try XCTUnwrap(r.transport.requests.last).url, resolvingAgainstBaseURL: false)?.queryItems)
        XCTAssertEqual(later.first { $0.name == "limit" }?.value, "100")
        XCTAssertNil(later.first { $0.name == "before" }, "later loads read only the newest page")
        XCTAssertEqual(r.transport.requests.count, 3)
        XCTAssertEqual(r.model.sms.entries.count, 4, "merged by message_id")
        XCTAssertEqual(r.model.sms.status, .unavailable)
        XCTAssertEqual(r.model.sms.unreadCount, 1)
        XCTAssertEqual(r.model.sms.banner, "Can't reach the Pixel for SMS right now.")
    }

    func testTheFirstLoadStopsAtAThousand() async {
        let r = ModelRig(enrolled: true)
        for p in 0..<6 {
            r.transport.answer("GET /v1/sms/messages", body: page((0..<200).map { sms(p * 200 + $0) }, next: "c\(p)"))
        }
        await r.model.sms.reload()
        XCTAssertEqual(r.transport.requests.count, 5)
        XCTAssertEqual(r.model.sms.entries.count, 1000)
    }

    func testOfflineAndNotSetUp() async {
        let r = ModelRig(enrolled: true)
        r.transport.fail("GET /v1/sms/messages", TransportError.unreachable("down"))
        await r.model.sms.reload()
        XCTAssertTrue(r.model.sms.offline)
        XCTAssertEqual(r.model.sms.banner, SMSRules.serverUnreachable)
        r.transport.answer("GET /v1/sms/messages", body: page([], status: "unconfigured"))
        await r.model.sms.reload()
        XCTAssertFalse(r.model.sms.offline)
        XCTAssertFalse(r.model.sms.composerOn)
        XCTAssertEqual(r.model.sms.baseline, .distantPast, "an empty first load: everything after it is new")
        XCTAssertEqual(
            r.model.sms.send(to: "0612345678", body: "Hi"),
            .unavailable("Texts are off or the Pixel isn't set up yet.")
        )
        XCTAssertTrue(r.model.sms.pending.isEmpty)
    }

    func testSendChecksTheRecipientAndTheBodyFirst() async {
        let r = ModelRig(enrolled: true)
        r.transport.answer("GET /v1/sms/messages", body: page([], maxChars: 10))
        await r.model.sms.reload()
        XCTAssertEqual(r.model.sms.send(to: "0900 1234567", body: "Hi"), .recipient("Premium-rate numbers can't be texted from Link."))
        XCTAssertEqual(r.model.sms.send(to: "1233", body: "Hi"), .recipient("This number can't be texted from Link."))
        XCTAssertEqual(r.model.sms.send(to: "112", body: "Hi"), .recipient("Emergency numbers can't be texted from Link."))
        XCTAssertEqual(r.model.sms.send(to: "0612345678", body: "Hi 😀"), .body("Emoji and some symbols can't be sent by SMS."))
        XCTAssertEqual(r.model.sms.send(to: "0612345678", body: "12345678901"), .body("Too long for one SMS: 11 of 10 characters."))
        XCTAssertEqual(r.model.sms.send(to: "0612345678", body: "  "), .body(""))
        await r.settle()
        XCTAssertEqual(posts(r).count, 0)
    }

    func testASentMessage() async throws {
        let r = ModelRig(enrolled: true)
        let sent = sms(1, "outbound", body: "On my way!\nSee you", by: thisPhone)
        r.transport.answer("POST /v1/sms/messages", status: 201, body: one(sent))
        XCTAssertEqual(r.model.sms.send(to: "06 1234 5678", body: "On my way!\r\nSee you"), .started(peer: peer))
        XCTAssertEqual(r.model.sms.pending.first?.state, .sending)
        XCTAssertEqual(bubbles(r.model.sms.thread(peer: peer, calendar: calendar)).last?.status, "Sending…")
        await r.settle()
        XCTAssertTrue(r.model.sms.pending.isEmpty)
        XCTAssertEqual(r.model.sms.entries[sent.messageId]?.message, sent)

        let post = try XCTUnwrap(posts(r).first)
        let k = try XCTUnwrap(key(post))
        XCTAssertNotNil(uuid.firstMatch(in: k, range: NSRange(k.startIndex..., in: k)), "a lowercase UUID: \(k)")
        XCTAssertEqual(post.timeout, 90, "the Pixel may take its time")
        let body = try XCTUnwrap(JSONSerialization.jsonObject(with: post.body ?? Data()) as? [String: String])
        XCTAssertEqual(body, ["to": peer, "body": "On my way!\nSee you"])

        r.transport.answer("POST /v1/sms/messages", status: 201, body: one(sms(2, "outbound", by: thisPhone)))
        r.model.sms.send(to: peer, body: "Hi")
        await r.settle()
        XCTAssertNotEqual(key(posts(r)[1]), k, "a new tap gets a new key")
    }

    func testNoAnswerIsNotSureAndCheckNowAsksWithTheSameKey() async throws {
        let r = ModelRig(enrolled: true)
        r.transport.fail("POST /v1/sms/messages", TransportError.unreachable("timed out"))
        r.model.sms.send(to: peer, body: "On my way!")
        await r.settle()
        XCTAssertEqual(r.model.sms.pending.first?.state, .unsure)
        let b = try XCTUnwrap(bubbles(r.model.sms.thread(peer: peer, calendar: calendar)).last)
        XCTAssertEqual(b.status, "Not sure it was sent")
        XCTAssertEqual(b.actions, [.checkNow], "no Try again before it's checked")
        XCTAssertEqual(r.model.sms.conversations(calendar: calendar).first?.trouble, .notSure)

        r.model.sms.perform(.tryAgain, on: b.id)
        r.model.sms.perform(.delete, on: b.id)
        await r.settle()
        XCTAssertEqual(posts(r).count, 1, "an unsure send can only be checked")
        XCTAssertEqual(r.model.sms.pending.count, 1)

        for (status, code) in [(404, "not_found"), (503, "sms_unavailable")] {
            r.transport.answer("POST /v1/sms/check", status: status, body: error(code))
            r.model.sms.perform(.checkNow, on: b.id)
            await r.settle()
            XCTAssertEqual(r.model.sms.pending.first?.state, .unsure)
            XCTAssertEqual(r.model.sms.pending.first?.checkFailed, true)
            r.model.sms.perform(.tryAgain, on: b.id)
            await r.settle()
            XCTAssertEqual(posts(r).count, 1)
        }

        // A later check can return the stored result.
        let sent = sms(1, "outbound", body: "On my way!", by: thisPhone)
        r.transport.answer("POST /v1/sms/check", body: one(sent))
        r.model.sms.perform(.checkNow, on: b.id)
        XCTAssertEqual(r.model.sms.pending.first?.busy, true)
        await r.settle()
        XCTAssertTrue(r.model.sms.pending.isEmpty)
        XCTAssertEqual(posts(r).count, 1)
        let check = try XCTUnwrap(r.transport.requests.last { $0.url.path == "/v1/sms/check" })
        let body = try LinkJSON.decode(SMSCheckRequest.self, from: XCTUnwrap(check.body))
        XCTAssertEqual(key(posts(r)[0]), body.idempotencyKey)
        XCTAssertEqual(r.paths().filter { $0.contains("reconcile") || $0.contains("retry") }, [])
        XCTAssertEqual(bubbles(r.model.sms.thread(peer: peer, calendar: calendar)).map(\.body), ["On my way!"], "one bubble")
    }

    func testAClosedLookupCanOnlyBeRemovedOnThisPhone() async throws {
        let r = ModelRig(enrolled: true)
        r.transport.fail("POST /v1/sms/messages", TransportError.unreachable("timed out"))
        r.model.sms.send(to: peer, body: "On my way!")
        await r.settle()
        let id = pendingId(r)
        r.transport.answer("POST /v1/sms/check", status: 409, body: error("sms_send_unknown"))
        r.model.sms.perform(.checkNow, on: id)
        await r.settle()
        let bubble = try XCTUnwrap(bubbles(r.model.sms.thread(peer: peer, calendar: calendar)).last)
        XCTAssertEqual(bubble.actions, [.delete])
        let paths = r.paths()
        r.model.sms.perform(.checkNow, on: id)
        r.model.sms.perform(.tryAgain, on: id)
        r.model.sms.perform(.delete, on: id)
        await r.settle()
        XCTAssertTrue(r.model.sms.pending.isEmpty)
        XCTAssertEqual(r.paths(), paths)
    }

    func testServerErrorsOtherThanADefiniteRefusalAreNotSure() async {
        for (status, body) in [(500, error("internal")), (502, ""), (503, ""), (504, error("timeout"))] {
            let r = ModelRig(enrolled: true)
            r.transport.answer("POST /v1/sms/messages", status: status, body: body)
            r.model.sms.send(to: peer, body: "Hi")
            await r.settle()
            XCTAssertEqual(r.model.sms.pending.first?.state, .unsure, "\(status) \(body)")
        }
        let r = ModelRig(enrolled: true)
        r.transport.answer("POST /v1/sms/messages", status: 200, body: "not json")
        r.model.sms.send(to: peer, body: "Hi")
        await r.settle()
        XCTAssertEqual(r.model.sms.pending.first?.state, .unsure, "an answer that can't be read")
    }

    func testARefusalIsNotSentWithTryAgainAndDelete() async throws {
        let r = ModelRig(enrolled: true)
        r.transport.answer("POST /v1/sms/messages", status: 503, body: error("sms_unavailable"))
        r.model.sms.send(to: peer, body: "Hi")
        await r.settle()
        XCTAssertEqual(r.model.sms.pending.first?.state, .notSent("Couldn't reach the Pixel."))
        var b = try XCTUnwrap(bubbles(r.model.sms.thread(peer: peer, calendar: calendar)).last)
        XCTAssertEqual(b.status, "Not sent · Couldn't reach the Pixel.")
        XCTAssertEqual(b.actions, [.tryAgain, .delete])

        r.transport.answer("POST /v1/sms/messages", status: 429, body: error("rate_limited", retryAfter: 42))
        r.model.sms.perform(.tryAgain, on: b.id)
        XCTAssertEqual(r.model.sms.pending.first?.state, .sending)
        await r.settle()
        XCTAssertEqual(r.model.sms.pending.first?.state, .notSent("Too many messages in a short time. Try again in 42 s."))
        XCTAssertEqual(key(posts(r)[0]), key(posts(r)[1]), "Try again keeps the key")

        r.transport.answer("POST /v1/sms/messages", status: 201, body: one(sms(1, "outbound", body: "Hi", by: thisPhone)))
        r.model.sms.perform(.tryAgain, on: b.id)
        await r.settle()
        XCTAssertTrue(r.model.sms.pending.isEmpty)

        r.transport.answer("POST /v1/sms/messages", status: 403, body: error("device_disabled"))
        r.model.sms.send(to: peer, body: "Again")
        await r.settle()
        b = try XCTUnwrap(bubbles(r.model.sms.thread(peer: peer, calendar: calendar)).last)
        XCTAssertEqual(b.status, "Not sent · This phone is paused on the server.")
        r.model.sms.perform(.delete, on: b.id)
        XCTAssertTrue(r.model.sms.pending.isEmpty)
    }

    func testAlreadySentAfterAllReloads() async {
        let r = ModelRig(enrolled: true)
        r.transport.answer("POST /v1/sms/messages", status: 409, body: error("sms_already_sent"))
        r.transport.answer("GET /v1/sms/messages", body: page([sms(1, "outbound", body: "Hi", by: thisPhone)]))
        r.model.sms.send(to: peer, body: "Hi")
        await r.settle()
        XCTAssertEqual(r.model.sms.pending.first?.state, .notSent("An earlier try with the same text was sent after all."))
        XCTAssertEqual(r.model.sms.entries.count, 1, "the earlier one shows as sent")
    }

    func testUncertainIsCheckedNeverResent() async throws {
        let r = ModelRig(enrolled: true)
        let uncertain = sms(1, "outbound", status: "uncertain", body: "On my way!", by: thisPhone, created: "2026-12-10T20:05:00Z", updated: "2026-12-10T20:05:20Z")
        r.transport.answer("POST /v1/sms/messages", status: 202, body: one(uncertain))
        r.model.sms.send(to: peer, body: "On my way!")
        await r.settle()
        var b = try XCTUnwrap(bubbles(r.model.sms.thread(peer: peer, calendar: calendar)).last)
        XCTAssertEqual(b.id, uncertain.messageId)
        XCTAssertEqual(b.status, "Not sure it was sent")
        XCTAssertEqual(b.actions, [.checkNow])

        r.model.sms.perform(.tryAgain, on: b.id)
        await r.settle()
        XCTAssertFalse(r.paths().contains { $0.hasSuffix("/retry") }, "no retry of an uncertain message")

        // Still inside the grace window.
        r.transport.answer("POST /v1/sms/messages/\(uncertain.messageId)/reconcile", body: one(uncertain))
        r.model.sms.perform(.checkNow, on: b.id)
        XCTAssertEqual(r.model.sms.notes[b.id]?.busy, true)
        await r.settle()
        b = try XCTUnwrap(bubbles(r.model.sms.thread(peer: peer, calendar: calendar)).last)
        XCTAssertEqual(b.note, "Still not confirmed. Link checks again shortly.")
        let reconcile = try XCTUnwrap(r.transport.requests.last)
        XCTAssertEqual(reconcile.timeout, 90)

        // The Pixel reported it sent.
        var sent = uncertain
        sent.status = "sent"
        sent.updatedAt = "2026-12-10T20:05:40Z"
        r.transport.answer("POST /v1/sms/messages/\(uncertain.messageId)/reconcile", body: one(sent))
        r.model.sms.perform(.checkNow, on: b.id)
        await r.settle()
        b = try XCTUnwrap(bubbles(r.model.sms.thread(peer: peer, calendar: calendar)).last)
        XCTAssertEqual(b.status, "21:05 · This phone")
        XCTAssertNil(b.note)
        XCTAssertEqual(posts(r).count, 1, "never sent again")

        // Can't reach the Pixel to check.
        let other = sms(2, "outbound", status: "uncertain", by: thisPhone)
        r.model.sms.apply(other)
        r.transport.answer("POST /v1/sms/messages/\(other.messageId)/reconcile", status: 503, body: error("sms_unavailable"))
        r.model.sms.perform(.checkNow, on: other.messageId)
        await r.settle()
        XCTAssertEqual(r.model.sms.notes[other.messageId]?.text, "Couldn't reach the Pixel.")
    }

    func testFailedIsTriedAgainThroughRetry() async throws {
        let r = ModelRig(enrolled: true)
        let failed = sms(1, "outbound", status: "failed", body: "Bring the tickets", by: thisPhone, created: "2026-12-10T20:27:00Z")
        r.model.sms.apply(failed)
        let id = failed.messageId

        r.transport.answer("POST /v1/sms/messages/\(id)/retry", status: 409, body: error("sms_reconcile_required"))
        r.model.sms.perform(.tryAgain, on: id)
        await r.settle()
        XCTAssertEqual(r.model.sms.notes[id]?.text, "Still checking with the Pixel. Try again in a moment.")

        var sent = failed
        sent.status = "sent"
        sent.updatedAt = "2026-12-10T20:28:00Z"
        r.transport.answer("POST /v1/sms/messages/\(id)/retry", status: 409, body: error("sms_already_sent"))
        r.transport.answer("GET /v1/sms/messages/\(id)", body: one(sent))
        r.model.sms.perform(.tryAgain, on: id)
        await r.settle()
        XCTAssertEqual(r.model.sms.entries[id]?.message.statusValue, .sent)
        XCTAssertNil(r.model.sms.notes[id])

        let again = sms(2, "outbound", status: "failed", by: thisPhone)
        r.model.sms.apply(again)
        var retried = again
        retried.status = "sent"
        retried.updatedAt = "2026-12-10T20:30:00Z"
        r.transport.answer("POST /v1/sms/messages/\(again.messageId)/retry", body: one(retried))
        r.model.sms.perform(.tryAgain, on: again.messageId)
        await r.settle()
        XCTAssertEqual(r.model.sms.entries[again.messageId]?.message.statusValue, .sent)
        XCTAssertEqual(r.transport.requests.last?.timeout, 90)
        XCTAssertEqual(posts(r).count, 0, "a retry is never a new send")
    }

    func testTheEventCanComeBeforeTheAnswer() async {
        let r = ModelRig(enrolled: true)
        let gate = Gate()
        let sent = sms(1, "outbound", body: "On my way!", by: thisPhone, created: "2026-12-10T21:04:05Z")
        r.transport.hold("POST /v1/sms/messages", until: gate)
        r.transport.answer("POST /v1/sms/messages", status: 201, body: one(sent))
        r.model.sms.send(to: peer, body: "On my way!")
        for _ in 0..<100 { await Task.yield() }
        XCTAssertEqual(posts(r).count, 1)
        r.model.sms.apply(sent)
        XCTAssertTrue(r.model.sms.pending.isEmpty, "the event's message takes the bubble's place")
        XCTAssertEqual(bubbles(r.model.sms.thread(peer: peer, calendar: calendar)).count, 1)
        gate.release()
        await r.settle()
        XCTAssertEqual(bubbles(r.model.sms.thread(peer: peer, calendar: calendar)).count, 1)
    }

    func testAnEarlierIdenticalTextDoesNotHideAnUnsentOne() async {
        let r = ModelRig(enrolled: true)
        let earlier = sms(1, "outbound", body: "On my way!", by: thisPhone, created: "2026-12-10T21:03:30Z")
        r.transport.answer("GET /v1/sms/messages", body: page([earlier]))
        await r.model.sms.reload()
        r.transport.fail("POST /v1/sms/messages", TransportError.unreachable("down"))
        r.model.sms.send(to: peer, body: "On my way!")
        await r.settle()
        XCTAssertEqual(r.model.sms.pending.first?.state, .unsure, "the earlier text was on the phone already")

        // A reload brings the earlier one again: still not this send's.
        r.transport.answer("GET /v1/sms/messages", body: page([earlier]))
        await r.model.sms.reload()
        XCTAssertEqual(r.model.sms.pending.count, 1)

        let mine = sms(2, "outbound", body: "On my way!", by: thisPhone, created: "2026-12-10T21:04:06Z")
        r.model.sms.apply(mine)
        XCTAssertTrue(r.model.sms.pending.isEmpty, "a new one is")
        XCTAssertEqual(bubbles(r.model.sms.thread(peer: peer, calendar: calendar)).map(\.id), [earlier.messageId, mine.messageId])
    }

    func testUnreadIsPerPhoneAndRemembered() async {
        let r = ModelRig(enrolled: true)
        r.transport.answer("GET /v1/sms/messages", body: page([sms(1, created: "2026-12-10T20:00:00Z")]))
        await r.model.sms.reload()
        XCTAssertEqual(r.model.sms.unreadCount, 0)
        r.model.sms.apply(sms(2, body: "New", created: "2026-12-10T21:00:00Z"))
        r.model.sms.apply(sms(3, peer: "Odido", body: "Bundel", created: "2026-12-10T21:01:00Z"))
        XCTAssertEqual(r.model.sms.unreadCount, 2)
        XCTAssertEqual(r.model.sms.conversations(calendar: calendar).map(\.unread), [1, 1])
        r.model.sms.markRead(peer: peer)
        XCTAssertEqual(r.model.sms.unreadCount, 1)
        XCTAssertEqual(r.local.smsReadUpTo, [peer: date("2026-12-10T21:00:00Z")])

        // An older view of a message doesn't replace a newer one.
        var older = sms(2, body: "New", created: "2026-12-10T21:00:00Z")
        older.status = "unknown"
        older.updatedAt = "2026-12-10T20:59:00Z"
        r.model.sms.apply(older)
        XCTAssertEqual(r.model.sms.entries[older.messageId]?.message.status, "received")

        // A relaunch reads the markers back.
        let again = SMSModel(local: r.local, now: { Date() })
        XCTAssertEqual(again.readUpTo, [peer: date("2026-12-10T21:00:00Z")])
        XCTAssertEqual(again.baseline, date("2026-12-10T20:00:00Z"))
    }

    func testPullToRefreshSyncsFirst() async {
        let r = ModelRig(enrolled: true)
        r.transport.answer("POST /v1/sms/sync", fixture: "sms_sync_response.json")
        r.transport.answer("GET /v1/sms/messages", fixture: "sms_messages_response.json")
        r.transport.answer("GET /v1/sms/messages", body: page([]))
        await r.model.sms.refresh()
        XCTAssertEqual(r.paths(), ["POST /v1/sms/sync", "GET /v1/sms/messages", "GET /v1/sms/messages"])
        XCTAssertEqual(r.model.sms.entries.count, 2)
        XCTAssertEqual(r.model.sms.conversations(calendar: calendar).first?.trouble, .notSure)

        r.transport.answer("POST /v1/sms/sync", status: 503, body: error("sms_unavailable"))
        r.transport.answer("GET /v1/sms/messages", body: page([], status: "unavailable"))
        await r.model.sms.refresh()
        XCTAssertEqual(r.model.sms.status, .unavailable, "the list still loads")
    }

    func testTheEngineForwardsSMSEventsAndConnects() async {
        let r = EngineRig()
        r.engine.setForeground(true)
        await r.settle()
        XCTAssertEqual(r.listener.connects, 1)
        let m = sms(7, body: "Over the stream", created: "2026-12-10T21:04:00Z")
        r.backend.emit(.sms(m))
        await r.settle()
        XCTAssertEqual(r.listener.sms, [m])
        r.backend.dropStream()
        await r.settle()
        await r.advance(1)
        XCTAssertEqual(r.listener.connects, 2, "a reconnect may have missed events")
    }

    func testStreamEventsReachTheInbox() async {
        let r = ModelRig(enrolled: true)
        let m = sms(7, body: "Over the stream", created: "2026-12-10T21:04:00Z")
        r.model.smsChanged(m)
        XCTAssertEqual(r.model.sms.entries[m.messageId]?.message, m)
        r.transport.answer("GET /v1/sms/messages", body: page([m, sms(8)]))
        r.model.streamConnected()
        await r.settle()
        XCTAssertEqual(
            Set(r.paths()), ["GET /v1/sms/messages", "GET /v1/favourites", "GET /v1/settings"],
            "a (re)connect reads the list, the favourites and the settings"
        )
        XCTAssertEqual(r.paths().count, 3)
        XCTAssertEqual(r.model.sms.entries.count, 2)

        let out = ModelRig()
        out.model.smsChanged(m)
        out.model.streamConnected()
        await out.settle()
        XCTAssertTrue(out.model.sms.entries.isEmpty)
        XCTAssertEqual(out.transport.requests.count, 0)
    }

    func testUnauthorizedSignsOutAndSignOutForgetsMessages() async {
        let r = ModelRig(enrolled: true)
        r.transport.answer("GET /v1/sms/messages", body: page([sms(1)]))
        await r.model.sms.reload()
        r.model.sms.markRead(peer: peer)
        XCTAssertNotNil(r.local.smsBaseline)
        r.model.signOutHere()
        XCTAssertTrue(r.model.sms.entries.isEmpty)
        XCTAssertNil(r.model.sms.status)
        XCTAssertNil(r.local.smsBaseline)
        XCTAssertEqual(r.local.smsReadUpTo, [:])

        let gone = ModelRig(enrolled: true)
        gone.transport.answer("POST /v1/sms/messages", status: 401, body: error("unauthorized"))
        gone.model.sms.send(to: peer, body: "Hi")
        await gone.settle()
        XCTAssertFalse(gone.model.enrolled)
        XCTAssertTrue(gone.model.signedOutByServer)
        XCTAssertTrue(gone.model.sms.pending.isEmpty)
    }

    func testNoBodyOrNumberInTheLog() async {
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
        model.selfDeviceId = { selfId }
        transport.answer("GET /v1/sms/messages", body: page([sms(1, body: "Secret inbound words")]))
        await model.reload()
        transport.answer("POST /v1/sms/messages", status: 202, body: one(sms(2, "outbound", status: "uncertain", body: "Secret outbound words", by: thisPhone)))
        model.send(to: "0612345678", body: "Secret outbound words")
        transport.fail("POST /v1/sms/messages", TransportError.unreachable("down"))
        model.send(to: "0612345678", body: "Secret third words")
        await model.settle()
        XCTAssertFalse(lines.all.isEmpty)
        for line in lines.all {
            XCTAssertFalse(line.contains("Secret"), line)
            XCTAssertFalse(line.contains("612345678"), line)
        }
    }

    func testPagingStopsOnRepeatedCursorAndEmptyPage() async {
        let r = ModelRig(enrolled: true)
        r.transport.answer("GET /v1/sms/messages", body: page([sms(1)], next: "cursor-loop"))
        r.transport.answer("GET /v1/sms/messages", body: page([sms(2)], next: "cursor-loop"))
        await r.model.sms.reload()
        XCTAssertEqual(r.paths(), ["GET /v1/sms/messages", "GET /v1/sms/messages"])
        XCTAssertEqual(r.model.sms.entries.count, 2)
    }

    /// The `limit` of each list request so far.
    func limits(_ r: ModelRig) -> [String] {
        r.transport.requests.filter { $0.url.path == "/v1/sms/messages" }.map {
            URLComponents(url: $0.url, resolvingAgainstBaseURL: false)?.queryItems?.first { $0.name == "limit" }?.value ?? ""
        }
    }

    /// Five texts over two pages, newest first: 5 4 | 3 2 1.
    func fiveTexts() async -> ModelRig {
        let r = ModelRig(enrolled: true)
        r.transport.answer("GET /v1/sms/messages", body: page([text(5), text(4)], next: "c4"))
        r.transport.answer("GET /v1/sms/messages", body: page([text(3), text(2), text(1)]))
        await r.model.sms.reload()
        XCTAssertEqual(r.model.sms.entries.count, 5)
        return r
    }

    func text(_ n: Int) -> SMSMessage { sms(n, created: "2026-12-10T20:0\(n):00Z") }

    /// Deleted on the other phone while this one missed the `deleted` event (offline, the
    /// stream down): the next load drops them, also from older pages and to an empty inbox.
    func testLoadsDropWhatWasDeletedWhileTheEventWasMissed() async {
        let r = await fiveTexts()

        // A quick load reads the newest page: what it covers (down to 3) and leaves out goes;
        // older messages it didn't read stay.
        r.transport.answer("GET /v1/sms/messages", body: page([text(5), text(3)], next: "c3"))
        await r.model.sms.reload()
        XCTAssertEqual(Set(r.model.sms.entries.keys), [smsId(5), smsId(3), smsId(2), smsId(1)])

        // The stream connects again: the whole inbox is read, older pages too.
        r.transport.answer("GET /v1/sms/messages", body: page([text(5)], next: "c5"))
        r.transport.answer("GET /v1/sms/messages", body: page([text(2)]))
        r.model.streamConnected()
        await r.settle()
        XCTAssertEqual(Set(r.model.sms.entries.keys), [smsId(5), smsId(2)])
        XCTAssertEqual(Array(limits(r).suffix(2)), ["200", "200"], "a resync reads in pages of 200")
        XCTAssertEqual(r.model.sms.unreadCount, 0)

        // Pull to refresh on an inbox emptied elsewhere.
        r.transport.answer("POST /v1/sms/sync", fixture: "sms_sync_response.json")
        r.transport.answer("GET /v1/sms/messages", body: page([]))
        await r.model.sms.refresh()
        XCTAssertTrue(r.model.sms.entries.isEmpty)
        XCTAssertTrue(r.model.sms.conversations(calendar: calendar).isEmpty)
    }

    /// What reaches this phone while a load is on its way (an event, a send's answer) isn't
    /// in its list; it stays. What's deleted meanwhile doesn't come back.
    func testALoadKeepsWhatChangedWhileItWasOnItsWay() async {
        let r = await fiveTexts()
        let gate = Gate()
        r.transport.hold("GET /v1/sms/messages", until: gate)
        r.transport.answer("GET /v1/sms/messages", body: page([text(5), text(4), text(3), text(2), text(1)]))
        let load = Task { await r.model.sms.reload(resync: true) }
        while limits(r).count < 3 { await Task.yield() }
        let arrived = sms(6, created: "2026-12-10T20:06:00Z")
        r.model.sms.apply(arrived)
        var changed = text(1)
        changed.updatedAt = "2026-12-10T20:07:00Z"
        r.model.sms.apply(changed)
        r.model.deleted(DeletedEvent(kind: "sms", ids: [smsId(4)]))
        gate.release()
        await load.value
        XCTAssertEqual(Set(r.model.sms.entries.keys), [smsId(6), smsId(5), smsId(3), smsId(2), smsId(1)])
        XCTAssertEqual(r.model.sms.entries[smsId(1)]?.message.updatedAt, "2026-12-10T20:07:00Z", "the newer view stays")

        // Another list, made before a delete on this phone; 3 was deleted elsewhere.
        let held = Gate()
        r.transport.hold("GET /v1/sms/messages", until: held)
        r.transport.answer("GET /v1/sms/messages", body: page([arrived, text(5), text(4), text(2), text(1)]))
        let again = Task { await r.model.sms.reload(resync: true) }
        while limits(r).count < 4 { await Task.yield() }
        r.transport.answer("POST /v1/sms/delete", status: 204)
        r.model.sms.perform(.delete, on: smsId(2))
        held.release()
        await again.value
        await r.settle()
        XCTAssertEqual(Set(r.model.sms.entries.keys), [smsId(6), smsId(5), smsId(1)], "3 deleted elsewhere; 4 and 2 deleted before: not back")
    }

    /// The stream connects while a load already asked the server: that list can be from
    /// before what the stream missed, so another load follows. Asked before it asks, it
    /// covers the resync itself.
    func testAResyncAskedDuringALoadReadsAgain() async {
        let r = await fiveTexts()
        let gate = Gate()
        r.transport.hold("GET /v1/sms/messages", until: gate)
        r.transport.answer("GET /v1/sms/messages", body: page([text(5), text(4)], next: "c4"))
        r.transport.answer("GET /v1/sms/messages", body: page([text(5), text(3)]))
        let load = Task { await r.model.sms.reload() }
        while limits(r).count < 3 { await Task.yield() }
        r.model.streamConnected()
        gate.release()
        await load.value
        await r.settle()
        XCTAssertEqual(Array(limits(r).suffix(2)), ["100", "200"], "the quick load, then the whole inbox")
        XCTAssertEqual(Set(r.model.sms.entries.keys), [smsId(5), smsId(3)])

        let before = limits(r).count
        r.transport.answer("GET /v1/sms/messages", body: page([text(5)]))
        r.model.sms.reloadSoon(resync: true)
        r.model.sms.reloadSoon(resync: true)
        await r.model.sms.reload(resync: true)
        await r.settle()
        XCTAssertEqual(limits(r).count, before + 1, "asked before the load asked the server: one load")
        XCTAssertEqual(Set(r.model.sms.entries.keys), [smsId(5)])
    }

    /// A resync that can't reach the server isn't tried in a loop; the next load reads the
    /// whole inbox instead of the newest page.
    func testAResyncOfflineWaitsForTheNextLoad() async {
        let r = await fiveTexts()
        r.transport.fail("GET /v1/sms/messages", TransportError.unreachable("down"))
        await r.model.sms.reload(resync: true)
        XCTAssertTrue(r.model.sms.offline)
        XCTAssertEqual(limits(r).count, 3, "tried once")
        XCTAssertEqual(r.model.sms.entries.count, 5, "nothing dropped while offline")

        r.transport.answer("GET /v1/sms/messages", body: page([text(5), text(1)]))
        await r.model.sms.reload()
        XCTAssertEqual(limits(r).last, "200")
        XCTAssertEqual(Set(r.model.sms.entries.keys), [smsId(5), smsId(1)])
        r.transport.answer("GET /v1/sms/messages", body: page([text(5), text(1)]))
        await r.model.sms.reload()
        XCTAssertEqual(limits(r).last, "100", "covered: back to the quick load")
    }

    func testClearIgnoresInFlightLoadResult() async {
        let r = ModelRig(enrolled: true)
        let gate = Gate()
        r.transport.hold("GET /v1/sms/messages", until: gate)
        r.transport.answer("GET /v1/sms/messages", body: page([sms(1)]))
        let task = Task { await r.model.sms.reload() }
        while r.transport.requests.isEmpty { await Task.yield() }
        r.model.sms.clear()
        gate.release()
        await task.value
        XCTAssertTrue(r.model.sms.entries.isEmpty)
        XCTAssertFalse(r.model.sms.loaded)
    }
}
