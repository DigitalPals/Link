import Foundation
import XCTest
@testable import LinkKit

/// WhatsApp photos and reply suggestions (contract 4.20): the shared fixtures, the limits a
/// photo is checked against before anything decodes or sends it, photo sends with one key
/// each that never keep the picture on disk, photos dropped with their message, and replies
/// that are asked for only when they fit and never shown once they don't.
@MainActor
final class WhatsAppPhotoTests: XCTestCase {
    static let anna = WhatsAppModelTests.anna
    static let key1 = WhatsAppModelTests.key1
    /// Link's ids for two photos this phone sent.
    static let sentA = "wm_a1a1a1a1b2b2b2b2c3c3c3c3d4d4d4d4"
    static let sentB = "wm_e5e5e5e5f6f6f6f6a7a7a7a7b8b8b8b8"
    /// The fixtures' newest message from Anna, a text.
    static let canal = "wm_8e7d6c5b4a39281706f5e4d3c2b1a090"
    /// The fixtures' photo from Anna, with a caption.
    static let boat = "wm_39281706f5e4d3c2b1a0998877665544"

    // MARK: Fixtures and rules

    func testThePhotoFixturesRoundTripAndTheRequestsMatchThem() throws {
        let photo = try LinkJSON.decode(WhatsAppPhoto.self, from: try Repo.fixture("whatsapp_photo.json"))
        let jpeg = try XCTUnwrap(WhatsAppPhotoRules.decode(photo))
        XCTAssertEqual(WhatsAppPhotoRules.jpegSize(jpeg)?.width, 16)
        XCTAssertEqual(WhatsAppPhotoRules.jpegSize(jpeg)?.height, 16)
        XCTAssertTrue(String(describing: photo).contains("base64 chars"), "never the picture")
        let send = SendWhatsAppPhotoRequest(chatId: Self.anna, text: "By the canal", jpeg: jpeg)
        try assertSameJSON(try LinkJSON.encode(send), try Repo.fixture("whatsapp_send_photo.json"), "send photo")
        XCTAssertFalse(String(describing: send).contains("canal"), "never the caption")
        try assertSameJSON(
            try LinkJSON.encode(WhatsAppSuggestionsRequest(messageId: Self.canal)), try Repo.fixture("whatsapp_suggestions_request.json"), "suggestions"
        )
        // The consent this app asks for names OpenAI, and every request says so.
        let asked = try JSONSerialization.jsonObject(with: try LinkJSON.encode(WhatsAppSuggestionsRequest(messageId: Self.canal))) as? [String: Any]
        XCTAssertEqual(asked?["provider"] as? String, "openai")
        XCTAssertEqual(Set(asked?.keys.map { $0 } ?? []), ["message_id", "provider"])
        let replies = try LinkJSON.decode(WhatsAppSuggestions.self, from: try Repo.fixture("whatsapp_suggestions.json"))
        XCTAssertEqual(WhatsAppPhotoRules.replies(replies.replies), replies.replies)
        // No caption goes as an empty text.
        let bare = try JSONSerialization.jsonObject(with: try LinkJSON.encode(SendWhatsAppPhotoRequest(chatId: Self.anna, text: "", jpeg: jpeg))) as? [String: Any]
        XCTAssertEqual(bare?["text"] as? String, "")
    }

    func testPhotoAvailableIsOptionalAndOnlyCountsForAPhotoNotDeleted() throws {
        var m = WhatsAppMessage(messageId: Self.boat, chatId: Self.anna, version: 1, direction: "inbound", kind: "photo", status: "received", createdAt: "2026-12-18T21:04:00Z")
        XCTAssertNil(m.photoAvailable)
        XCTAssertFalse(m.hasPhoto, "an older server: only on your primary phone")
        let plain = try XCTUnwrap(JSONSerialization.jsonObject(with: try LinkJSON.encode(m)) as? [String: Any])
        XCTAssertNil(plain["photo_available"], "encodes back as it came")
        m.photoAvailable = true
        XCTAssertTrue(m.hasPhoto)
        let encoded = try XCTUnwrap(JSONSerialization.jsonObject(with: try LinkJSON.encode(m)) as? [String: Any])
        XCTAssertEqual(encoded["photo_available"] as? Bool, true)
        m.revoked = true
        XCTAssertFalse(m.hasPhoto)
        m.revoked = nil
        m.kind = "video"
        XCTAssertFalse(m.hasPhoto)
    }

    func testOnlyJPEGsWithinLinksLimitsAreTaken() throws {
        let fixture = try XCTUnwrap(WhatsAppPhotoRules.decode(try LinkJSON.decode(WhatsAppPhoto.self, from: try Repo.fixture("whatsapp_photo.json"))))
        XCTAssertTrue(WhatsAppPhotoRules.acceptable(fixture))
        XCTAssertFalse(WhatsAppPhotoRules.acceptable(Data()))
        XCTAssertFalse(WhatsAppPhotoRules.acceptable(Data("\u{89}PNG\r\n".utf8)), "not a JPEG")
        XCTAssertFalse(WhatsAppPhotoRules.acceptable(Data([0xFF, 0xD8, 0xFF, 0xD9])), "no frame")
        XCTAssertFalse(WhatsAppPhotoRules.acceptable(Self.jpeg(width: 4097, height: 100)), "a side too long")
        XCTAssertFalse(WhatsAppPhotoRules.acceptable(Self.jpeg(width: 4000, height: 3500)), "more than 12 MP")
        XCTAssertTrue(WhatsAppPhotoRules.acceptable(Self.jpeg(width: 4000, height: 3000)))
        XCTAssertTrue(WhatsAppPhotoRules.acceptable(Self.jpeg(width: 2048, height: 1536, progressive: true)))
        var big = Self.jpeg(width: 100, height: 100)
        big.append(Data(count: WhatsAppPhotoRules.maxBytes))
        XCTAssertFalse(WhatsAppPhotoRules.acceptable(big), "over 2 MiB")
        XCTAssertNil(WhatsAppPhotoRules.decode(WhatsAppPhoto(jpeg: "not base64!")))
        XCTAssertNil(WhatsAppPhotoRules.decode(WhatsAppPhoto(jpeg: String(repeating: "A", count: 3_000_000))), "refused before decoding")
    }

    func testRepliesAreCleanedUpBeforeTheyShow() {
        XCTAssertEqual(WhatsAppPhotoRules.replies([]), [])
        XCTAssertEqual(
            WhatsAppPhotoRules.replies([" Ja, gezellig! ", "ja, gezellig!", "", "two\nlines", String(repeating: "x", count: 101), "Kan het later?", "Prima", "Top"]),
            ["Ja, gezellig!", "Kan het later?", "Prima"]
        )
        XCTAssertEqual(WhatsAppPhotoRules.caption("   ").text, "")
        XCTAssertEqual(WhatsAppPhotoRules.caption("By the canal").text, "By the canal")
        XCTAssertEqual(WhatsAppPhotoRules.caption(String(repeating: "a", count: 5000)).problem, .tooLong)
    }

    // MARK: Showing photos

    func testAPhotoLinkHoldsIsReadWhenShownAndKeptInMemory() async throws {
        let r = rig()
        await linked(r)
        await openAnna(r, photoAvailable: true)
        let wa = r.model.whatsapp
        XCTAssertEqual(photoState(wa, Self.boat), .idle)
        XCTAssertNil(bubble(wa, Self.boat)?.media, "no primary phone placeholder for a photo Link holds")
        XCTAssertEqual(bubble(wa, Self.boat)?.text, "Still on for the boat tour tomorrow?", "the caption")
        r.transport.answer("GET /v1/whatsapp/messages/\(Self.boat)/photo", fixture: "whatsapp_photo.json")
        wa.loadPhoto(Self.boat)
        wa.loadPhoto(Self.boat)
        await r.settle()
        XCTAssertEqual(count(r, "GET /v1/whatsapp/messages/\(Self.boat)/photo"), 1, "read once")
        let data = try XCTUnwrap(photoState(wa, Self.boat).flatMap { if case .ready(let d) = $0 { d } else { nil } })
        XCTAssertEqual(WhatsAppPhotoRules.jpegSize(data)?.width, 16)
        XCTAssertFalse(r.logs.all.joined().contains(data.base64EncodedString().prefix(24)), "never logged")
    }

    func testAnOlderServerKeepsThePhotoOnThePrimaryPhone() async throws {
        let r = rig()
        await linked(r)
        await openAnna(r, photoAvailable: nil)
        let wa = r.model.whatsapp
        XCTAssertNil(bubble(wa, Self.boat)?.photo)
        XCTAssertEqual(bubble(wa, Self.boat)?.media?.note, "Open it on your primary phone")
        wa.loadPhoto(Self.boat)
        await r.settle()
        XCTAssertEqual(count(r, "GET /v1/whatsapp/messages/\(Self.boat)/photo"), 0)
    }

    func testAPhotoLinkNoLongerHasSaysSoAndAFailureCanBeTriedAgain() async throws {
        let r = rig()
        await linked(r)
        await openAnna(r, photoAvailable: true)
        let wa = r.model.whatsapp
        r.transport.answer("GET /v1/whatsapp/messages/\(Self.boat)/photo", status: 503, body: #"{"error":{"code":"whatsapp_unavailable","message":"x"}}"#)
        wa.loadPhoto(Self.boat)
        await r.settle()
        XCTAssertEqual(photoState(wa, Self.boat), .failed)
        r.transport.answer("GET /v1/whatsapp/messages/\(Self.boat)/photo", status: 404, body: #"{"error":{"code":"not_found","message":"x"}}"#)
        wa.loadPhoto(Self.boat)
        await r.settle()
        XCTAssertEqual(photoState(wa, Self.boat), .gone)
        wa.loadPhoto(Self.boat)
        await r.settle()
        XCTAssertEqual(count(r, "GET /v1/whatsapp/messages/\(Self.boat)/photo"), 2, "gone isn't asked again")
    }

    func testABrokenOrOversizedAnswerIsNeverShown() async throws {
        let r = rig()
        await linked(r)
        await openAnna(r, photoAvailable: true)
        let huge = WhatsAppPhoto(jpeg: Self.jpeg(width: 5000, height: 5000))
        r.transport.answer("GET /v1/whatsapp/messages/\(Self.boat)/photo", body: String(decoding: try LinkJSON.encode(huge), as: UTF8.self))
        r.model.whatsapp.loadPhoto(Self.boat)
        await r.settle()
        XCTAssertEqual(photoState(r.model.whatsapp, Self.boat), .gone)
    }

    func testADeletedOrRemovedPhotoGoesFromMemoryAndALateAnswerIsDropped() async throws {
        let r = rig()
        await linked(r)
        await openAnna(r, photoAvailable: true)
        let wa = r.model.whatsapp
        r.transport.answer("GET /v1/whatsapp/messages/\(Self.boat)/photo", fixture: "whatsapp_photo.json")
        wa.loadPhoto(Self.boat)
        await r.settle()
        XCTAssertNotNil(wa.photos[Self.boat])
        // Deleted for everyone: a newer version without the photo.
        r.transport.answer("GET /v1/whatsapp/changes", body: try Self.changes(messages: [try Self.message(Self.boat, version: 99, revoked: true)]))
        wa.catchUp()
        await r.settle()
        XCTAssertNil(wa.photos[Self.boat])
        XCTAssertNil(bubble(wa, Self.boat)?.photo)
        XCTAssertEqual(bubble(wa, Self.boat)?.revoked, true)

        // Removed while its photo was on its way: the answer is dropped.
        let r2 = rig()
        await linked(r2)
        await openAnna(r2, photoAvailable: true)
        let gate = Gate()
        r2.transport.hold("GET /v1/whatsapp/messages/\(Self.boat)/photo", until: gate)
        r2.transport.answer("GET /v1/whatsapp/messages/\(Self.boat)/photo", fixture: "whatsapp_photo.json")
        r2.model.whatsapp.loadPhoto(Self.boat)
        for _ in 0..<20 { await Task.yield() }
        r2.model.whatsapp.apply(WhatsAppEvent(kind: "removed", removedMessageIds: [Self.boat]))
        gate.release()
        await r2.settle()
        XCTAssertNil(r2.model.whatsapp.photos[Self.boat], "nothing of a removed message stays")
    }

    func testPhotosGoAtSignOut() async throws {
        let r = rig()
        await linked(r)
        await openAnna(r, photoAvailable: true)
        r.transport.answer("GET /v1/whatsapp/messages/\(Self.boat)/photo", fixture: "whatsapp_photo.json")
        r.model.whatsapp.loadPhoto(Self.boat)
        await r.settle()
        r.model.whatsapp.clear()
        XCTAssertTrue(r.model.whatsapp.photos.isEmpty)
    }

    // MARK: Sending photos

    func testPhotosGoOneByOneWithTheirOwnKeyAndThePictureNeverReachesTheOutbox() async throws {
        let r = rig()
        await linked(r)
        await openAnna(r, photoAvailable: true)
        let wa = r.model.whatsapp
        XCTAssertTrue(wa.canSendPhotos(Self.anna))
        let a = Self.jpeg(width: 2048, height: 1536)
        let b = Self.jpeg(width: 1536, height: 2048)
        let gate = Gate()
        r.transport.hold("POST /v1/whatsapp/photos", until: gate)
        r.transport.answer("POST /v1/whatsapp/photos", status: 201, body: try Self.sent(Self.sentA, caption: "By the canal"))
        r.transport.answer("POST /v1/whatsapp/photos", status: 201, body: try Self.sent(Self.sentB, caption: nil))
        let started = wa.sendPhotos(chatId: Self.anna, [WhatsAppPhotoDraft(jpeg: a, caption: "By the canal"), WhatsAppPhotoDraft(jpeg: b, caption: "  ")])
        for _ in 0..<20 { await Task.yield() }
        XCTAssertEqual(count(r, "POST /v1/whatsapp/photos"), 1, "the second waits for the first")
        // Kept before it went: the key and caption, never the picture.
        let held = r.outbox.held
        XCTAssertEqual(held.count, 2)
        let keys = held.map(\.key)
        XCTAssertEqual(started, .started(key: keys[0]))
        XCTAssertNotEqual(keys[0], keys[1], "a key per photo")
        XCTAssertEqual(held.map(\.photo), [true, true])
        XCTAssertEqual(held.map(\.text), ["By the canal", ""])
        let file = String(decoding: try LinkJSON.encode(held), as: UTF8.self)
        XCTAssertFalse(file.contains(a.base64EncodedString().prefix(40)), "no picture in the outbox")
        XCTAssertFalse(file.contains("jpeg"))
        // The sends in progress show their own picture.
        XCTAssertEqual(bubble(wa, "pending:" + keys[0])?.photo?.data, a)
        gate.release()
        await r.settle()
        let posts = r.transport.requests.filter { $0.url.path == "/v1/whatsapp/photos" }
        XCTAssertEqual(posts.map { $0.headers["Idempotency-Key"] }, keys)
        let first = try XCTUnwrap(JSONSerialization.jsonObject(with: posts[0].body ?? Data()) as? [String: String])
        XCTAssertEqual(first["chat_id"], Self.anna)
        XCTAssertEqual(first["text"], "By the canal")
        XCTAssertEqual(first["jpeg"], a.base64EncodedString())
        let second = try XCTUnwrap(JSONSerialization.jsonObject(with: posts[1].body ?? Data()) as? [String: String])
        XCTAssertEqual(second["text"], "")
        XCTAssertEqual(second["jpeg"], b.base64EncodedString())
        XCTAssertTrue(wa.pending.isEmpty)
        XCTAssertTrue(r.outbox.held.isEmpty)
        // What was sent shows without being read back.
        XCTAssertEqual(wa.photos[Self.sentA], .ready(a))
        XCTAssertEqual(wa.photos[Self.sentB], .ready(b))
        XCTAssertEqual(count(r, "GET /v1/whatsapp/messages/\(Self.sentA)/photo"), 0)
    }

    func testAPhotoWithoutAnAnswerIsInDoubtAndCheckNowNeverSendsIt() async throws {
        let r = rig()
        await linked(r)
        await openAnna(r, photoAvailable: true)
        let wa = r.model.whatsapp
        r.transport.fail("POST /v1/whatsapp/photos", TransportError.unreachable("timeout"))
        wa.sendPhotos(chatId: Self.anna, [WhatsAppPhotoDraft(jpeg: Self.jpeg(width: 100, height: 100))])
        await r.settle()
        XCTAssertEqual(wa.pending.first?.state, .unsure)
        let key = try XCTUnwrap(wa.pending.first?.key)
        r.transport.answer("GET /v1/whatsapp/sends/\(key)", body: try Self.sent(Self.sentA, caption: nil))
        wa.perform(.checkNow, on: "pending:" + key)
        await r.settle()
        XCTAssertEqual(count(r, "POST /v1/whatsapp/photos"), 1, "never sent again")
        XCTAssertTrue(wa.pending.isEmpty)
    }

    func testAnOlderServerRefusesPhotosAndTheyAreNotOfferedAgain() async throws {
        let r = rig()
        await linked(r)
        await openAnna(r, photoAvailable: nil)
        let wa = r.model.whatsapp
        r.transport.answer("POST /v1/whatsapp/photos", status: 404, body: #"{"error":{"code":"not_found","message":"no route"}}"#)
        wa.sendPhotos(chatId: Self.anna, [WhatsAppPhotoDraft(jpeg: Self.jpeg(width: 100, height: 100))])
        await r.settle()
        XCTAssertEqual(wa.pending.first?.state, .notSent(WhatsAppText.photosUnsupported))
        XCTAssertFalse(wa.canSendPhotos(Self.anna))
        XCTAssertEqual(wa.sendPhotos(chatId: Self.anna, [WhatsAppPhotoDraft(jpeg: Self.jpeg(width: 100, height: 100))]), .unavailable(WhatsAppText.photosUnsupported))
    }

    func testPhotosAreCheckedBeforeAnyGoes() async throws {
        let r = rig()
        await linked(r)
        await openAnna(r, photoAvailable: true)
        let wa = r.model.whatsapp
        let good = WhatsAppPhotoDraft(jpeg: Self.jpeg(width: 100, height: 100))
        XCTAssertEqual(wa.sendPhotos(chatId: Self.anna, [good, WhatsAppPhotoDraft(jpeg: Data("png".utf8))]), .problem(WhatsAppText.photoCantPrepare))
        XCTAssertEqual(wa.sendPhotos(chatId: Self.anna, [good, WhatsAppPhotoDraft(jpeg: Self.jpeg(width: 5000, height: 100))]), .problem(WhatsAppText.photoCantPrepare))
        XCTAssertEqual(wa.sendPhotos(chatId: Self.anna, []), .problem(WhatsAppText.photoCantPrepare))
        XCTAssertEqual(wa.sendPhotos(chatId: Self.anna, Array(repeating: good, count: 11)), .problem(WhatsAppText.photoCantPrepare))
        r.outbox.failSaves = true
        XCTAssertEqual(wa.sendPhotos(chatId: Self.anna, [good]), .problem(WhatsAppText.notKept))
        await r.settle()
        XCTAssertEqual(count(r, "POST /v1/whatsapp/photos"), 0)
        XCTAssertTrue(wa.pending.isEmpty)
        let paused = rig()
        await linked(paused, status: WhatsAppModelTests.status("paused"))
        XCTAssertFalse(paused.model.whatsapp.canSendPhotos(Self.anna))
        if case .unavailable = paused.model.whatsapp.sendPhotos(chatId: Self.anna, [good]) {} else { XCTFail("paused sends nothing") }
    }

    func testAPhotoSendInDoubtAfterARestartCanBeAskedAboutButNeverSentAgain() async throws {
        let entry = WhatsAppOutboxEntry(
            key: Self.key1, chatId: Self.anna, to: nil, text: "By the canal", startedAt: date("2026-12-10T21:00:00Z"), account: "2026-12-18T20:15:00Z",
            deviceId: ModelRig.credentials.deviceId, photo: true
        )
        let r = rig(outbox: [entry])
        r.model.whatsapp.reloadOutbox()
        XCTAssertEqual(r.model.whatsapp.pending.first?.photo, true)
        // Link never got it: the key is fenced (and the link read again to be sure).
        r.transport.answer("GET /v1/whatsapp/sends/\(Self.key1)", status: 404, body: #"{"error":{"code":"not_found","message":"x"}}"#)
        r.transport.answer("GET /v1/whatsapp/status", fixture: "whatsapp_status.json")
        await linked(r)
        await openAnna(r, photoAvailable: true)
        let wa = r.model.whatsapp
        let b = try XCTUnwrap(bubble(wa, "pending:" + Self.key1))
        XCTAssertEqual(b.photo?.state, .notKept)
        XCTAssertEqual(b.text, "By the canal")
        guard case .notSent = wa.pending.first?.state else { return XCTFail("fenced: not sent") }
        XCTAssertEqual(b.actions, [.discard], "nothing to send again")
        wa.perform(.sendAgain, on: "pending:" + Self.key1)
        await r.settle()
        XCTAssertEqual(count(r, "POST /v1/whatsapp/photos"), 0)
    }

    // MARK: Reply suggestions

    func testRepliesAreOffByDefaultAndNothingIsAsked() async throws {
        let r = rig()
        await linked(r)
        await openAnna(r, photoAvailable: true)
        XCTAssertFalse(r.model.whatsapp.smartReplies)
        XCTAssertFalse(r.local.whatsappSmartReplies)
        XCTAssertEqual(r.model.whatsapp.quickReplies(Self.anna), [])
        XCTAssertEqual(count(r, "POST /v1/whatsapp/chats/\(Self.anna)/suggestions"), 0)
    }

    func testRepliesAreAskedForTheNewestReceivedTextAndOnlyFillTheDraft() async throws {
        let r = rig()
        await linked(r)
        r.transport.answer("POST /v1/whatsapp/chats/\(Self.anna)/suggestions", fixture: "whatsapp_suggestions.json")
        r.model.whatsapp.setSmartReplies(true)
        XCTAssertTrue(r.local.whatsappSmartReplies, "kept on this phone")
        await openAnna(r, photoAvailable: true)
        let wa = r.model.whatsapp
        let i = try XCTUnwrap(r.paths().firstIndex(of: "POST /v1/whatsapp/chats/\(Self.anna)/suggestions"))
        try assertSameJSON(r.transport.requests[i].body ?? Data(), try Repo.fixture("whatsapp_suggestions_request.json"), "only the message id and the provider")
        XCTAssertEqual(wa.quickReplies(Self.anna), ["Which side of the canal?", "Can you see the bike racks?"])
        wa.setDraft("x", for: Self.anna)
        XCTAssertEqual(wa.quickReplies(Self.anna), [], "not over a draft")
        wa.setDraft("", for: Self.anna)
        XCTAssertEqual(wa.quickReplies(Self.anna), ["Which side of the canal?", "Can you see the bike racks?"], "the same message: no new ask")
        await r.settle()
        XCTAssertEqual(count(r, "POST /v1/whatsapp/chats/\(Self.anna)/suggestions"), 1)
        XCTAssertFalse(r.paths().contains("POST /v1/whatsapp/messages"), "never sent")
        // Turned off: they go at once.
        wa.setSmartReplies(false)
        XCTAssertEqual(wa.quickReplies(Self.anna), [])
        XCTAssertFalse(r.local.whatsappSmartReplies)
    }

    func testAnAnswerForAMessageThatIsNoLongerTheNewestNeverShows() async throws {
        let r = rig()
        await linked(r)
        r.model.whatsapp.setSmartReplies(true)
        let gate = Gate()
        r.transport.hold("POST /v1/whatsapp/chats/\(Self.anna)/suggestions", until: gate)
        // Answers go in the order requests finish: the held (older) one finishes last.
        r.transport.answer("POST /v1/whatsapp/chats/\(Self.anna)/suggestions", body: #"{"replies":["Coming!"]}"#)
        await openAnna(r, photoAvailable: true, settle: false)
        for _ in 0..<50 { await Task.yield() }
        // Anna's newer message arrives, then the answer about the older one.
        let newer = try Self.message("wm_9f8e7d6c5b4a39281706f5e4d3c2b1a0", version: 1, created: "2026-12-19T09:45:00Z", text: "Here!")
        r.transport.answer("GET /v1/whatsapp/changes", body: try Self.changes(messages: [newer]))
        r.transport.answer("POST /v1/whatsapp/chats/\(Self.anna)/suggestions", fixture: "whatsapp_suggestions.json")
        r.transport.answer("POST /v1/whatsapp/chats/\(Self.anna)/read", fixture: "whatsapp_chat_response.json")
        r.transport.answer("GET /v1/whatsapp/status", fixture: "whatsapp_status.json")
        r.model.whatsapp.catchUp()
        for _ in 0..<50 { await Task.yield() }
        gate.release()
        await r.settle()
        XCTAssertEqual(r.model.whatsapp.quickReplies(Self.anna), ["Coming!"], "only replies for the newest message")
        let asked = r.transport.requests.filter { $0.url.path.hasSuffix("/suggestions") }.compactMap { try? JSONSerialization.jsonObject(with: $0.body ?? Data()) as? [String: String] }
        XCTAssertEqual(asked.map { $0["message_id"] }, [Self.canal, "wm_9f8e7d6c5b4a39281706f5e4d3c2b1a0"])
    }

    func testNoRepliesForMyOwnLastMessageAPhotoOrWhileItCantSend() async throws {
        // Mine last.
        let r = rig()
        await linked(r)
        r.model.whatsapp.setSmartReplies(true)
        let mine = try Self.message("wm_9f8e7d6c5b4a39281706f5e4d3c2b1a0", version: 1, created: "2026-12-19T09:45:00Z", text: "On my way", outbound: true)
        await openAnna(r, photoAvailable: true, extra: [mine])
        XCTAssertEqual(count(r, "POST /v1/whatsapp/chats/\(Self.anna)/suggestions"), 0)
        // A photo last.
        let r2 = rig()
        await linked(r2)
        r2.model.whatsapp.setSmartReplies(true)
        let photo = try Self.message("wm_9f8e7d6c5b4a39281706f5e4d3c2b1a0", version: 1, created: "2026-12-19T09:45:00Z", text: nil, kind: "photo")
        await openAnna(r2, photoAvailable: true, extra: [photo])
        XCTAssertEqual(count(r2, "POST /v1/whatsapp/chats/\(Self.anna)/suggestions"), 0)
        // Paused.
        let r3 = rig()
        await linked(r3, status: WhatsAppModelTests.status("paused"))
        r3.model.whatsapp.setSmartReplies(true)
        await openAnna(r3, photoAvailable: true)
        XCTAssertEqual(count(r3, "POST /v1/whatsapp/chats/\(Self.anna)/suggestions"), 0)
        XCTAssertEqual(r3.model.whatsapp.quickReplies(Self.anna), [])
    }

    func testSilenceAndAnOlderServerShowNothingAndAreNotAskedAgain() async throws {
        let r = rig()
        await linked(r)
        r.model.whatsapp.setSmartReplies(true)
        r.transport.answer("POST /v1/whatsapp/chats/\(Self.anna)/suggestions", body: #"{"replies":[]}"#)
        await openAnna(r, photoAvailable: true)
        XCTAssertEqual(r.model.whatsapp.quickReplies(Self.anna), [])
        r.model.whatsapp.close(Self.anna)
        r.model.whatsapp.open(Self.anna)
        await r.settle()
        XCTAssertEqual(count(r, "POST /v1/whatsapp/chats/\(Self.anna)/suggestions"), 1, "the same message isn't asked about twice")

        let old = rig()
        await linked(old)
        old.model.whatsapp.setSmartReplies(true)
        old.transport.answer("POST /v1/whatsapp/chats/\(Self.anna)/suggestions", status: 404, body: #"{"error":{"code":"not_found","message":"x"}}"#)
        await openAnna(old, photoAvailable: nil)
        XCTAssertEqual(old.model.whatsapp.quickReplies(Self.anna), [])
        let newer = try Self.message("wm_9f8e7d6c5b4a39281706f5e4d3c2b1a0", version: 1, created: "2026-12-19T09:45:00Z", text: "Here!")
        old.transport.answer("GET /v1/whatsapp/changes", body: try Self.changes(messages: [newer]))
        old.transport.answer("POST /v1/whatsapp/chats/\(Self.anna)/read", fixture: "whatsapp_chat_response.json")
        old.transport.answer("GET /v1/whatsapp/status", fixture: "whatsapp_status.json")
        old.model.whatsapp.catchUp()
        await old.settle()
        XCTAssertEqual(count(old, "POST /v1/whatsapp/chats/\(Self.anna)/suggestions"), 1, "an older server isn't asked again")
    }

    func testAnEditOfTheSameMessageAsksAgainAndDropsTheOlderAnswer() async throws {
        let r = rig()
        await linked(r)
        r.model.whatsapp.setSmartReplies(true)
        let gate = Gate()
        r.transport.hold("POST /v1/whatsapp/chats/\(Self.anna)/suggestions", until: gate)
        // The held (first) request finishes last and gets the last answer.
        r.transport.answer("POST /v1/whatsapp/chats/\(Self.anna)/suggestions", body: #"{"replies":["See you at the bridge!"]}"#)
        await openAnna(r, photoAvailable: true, settle: false)
        for _ in 0..<50 { await Task.yield() }
        // Anna edits her message: the same id, a newer version.
        var edited = try XCTUnwrap(
            (try JSONSerialization.jsonObject(with: try Repo.fixture("whatsapp_messages_response.json")) as? [String: Any])?["messages"] as? [[String: Any]]
        ).first { $0["message_id"] as? String == Self.canal } ?? [:]
        edited["version"] = 500
        edited["text"] = "I’m by the bridge now 👋"
        edited["edited_at"] = "2026-12-19T09:44:00Z"
        r.transport.answer("GET /v1/whatsapp/changes", body: try Self.changes(messages: [edited]))
        r.transport.answer("POST /v1/whatsapp/chats/\(Self.anna)/suggestions", fixture: "whatsapp_suggestions.json")
        r.model.whatsapp.catchUp()
        for _ in 0..<50 { await Task.yield() }
        gate.release()
        await r.settle()
        XCTAssertEqual(count(r, "POST /v1/whatsapp/chats/\(Self.anna)/suggestions"), 2, "asked again for the edit")
        XCTAssertEqual(r.model.whatsapp.quickReplies(Self.anna), ["See you at the bridge!"], "the answer for the version on screen only")
    }

    func testASuggestionFailureNeverMarksWhatsAppOfflineOrHoldsASend() async throws {
        let r = rig()
        await linked(r)
        r.model.whatsapp.setSmartReplies(true)
        let gate = Gate()
        r.transport.hold("POST /v1/whatsapp/chats/\(Self.anna)/suggestions", until: gate)
        r.transport.fail("POST /v1/whatsapp/chats/\(Self.anna)/suggestions", TransportError.unreachable("timeout"))
        await openAnna(r, photoAvailable: true, settle: false)
        for _ in 0..<50 { await Task.yield() }
        // While the suggestions are still on their way, a text goes at once.
        let wa = r.model.whatsapp
        r.transport.answer("POST /v1/whatsapp/messages", status: 201, fixture: "whatsapp_message_response.json")
        wa.setDraft("On my way", for: Self.anna)
        guard case .started = wa.send(chatId: Self.anna) else { return XCTFail("sending isn't held by suggestions") }
        for _ in 0..<50 { await Task.yield() }
        XCTAssertTrue(r.paths().contains("POST /v1/whatsapp/messages"))
        gate.release()
        await r.settle()
        XCTAssertEqual(wa.connection, .connected(syncing: false), "a failed suggestion isn't an offline Link")
        XCTAssertFalse(wa.unreachable)
        XCTAssertEqual(wa.quickReplies(Self.anna), [])
        XCTAssertTrue(wa.canSendPhotos(Self.anna))
    }

    func testGoingToAnotherChatAndBackDuringThePauseStillAsks() async throws {
        let r = rig()
        await linked(r)
        let pause = Gate()
        r.model.whatsapp.wait = { _ in await pause.wait() }
        r.model.whatsapp.setSmartReplies(true)
        r.transport.answer("POST /v1/whatsapp/chats/\(Self.anna)/suggestions", fixture: "whatsapp_suggestions.json")
        await openAnna(r, photoAvailable: true, settle: false)
        for _ in 0..<100 { await Task.yield() }
        // Milo's chat, whose newest message is his text too: it asks for its own replies.
        let milo = WhatsAppModelTests.milo
        let page = String(decoding: try Repo.fixture("whatsapp_messages_response.json"), as: UTF8.self).replacingOccurrences(of: Self.anna, with: milo)
        r.transport.answer("GET /v1/whatsapp/chats/\(milo)/messages", body: page)
        r.transport.answer("POST /v1/whatsapp/chats/\(milo)/read", body: String(decoding: try Repo.fixture("whatsapp_chat_response.json"), as: UTF8.self).replacingOccurrences(of: Self.anna, with: milo))
        r.transport.answer("GET /v1/whatsapp/status", fixture: "whatsapp_status.json")
        r.model.whatsapp.open(milo)
        for _ in 0..<100 { await Task.yield() }
        // Back to Anna before either pause ends.
        r.model.whatsapp.open(Self.anna)
        pause.release()
        await r.settle()
        XCTAssertEqual(count(r, "POST /v1/whatsapp/chats/\(Self.anna)/suggestions"), 1, "Anna's ask went after all")
        XCTAssertEqual(count(r, "POST /v1/whatsapp/chats/\(milo)/suggestions"), 0, "Milo's chat was left")
        XCTAssertEqual(r.model.whatsapp.quickReplies(Self.anna), ["Which side of the canal?", "Can you see the bike racks?"])
    }

    /// Turned on while they went to Google Gemini: off, with Settings' notice, until the person
    /// agrees to OpenAI. Nothing is asked meanwhile.
    func testAGeminiChoiceAsksAgain() async throws {
        let r = rig()
        r.local.whatsappRepliesAskAgain = true
        r.model.reloadLocalState()
        XCTAssertTrue(r.model.whatsapp.repliesAskAgain)
        XCTAssertFalse(r.model.whatsapp.smartReplies)
        await linked(r)
        await openAnna(r, photoAvailable: true)
        XCTAssertEqual(count(r, "POST /v1/whatsapp/chats/\(Self.anna)/suggestions"), 0)
        r.model.whatsapp.setSmartReplies(true)
        XCTAssertFalse(r.model.whatsapp.repliesAskAgain)
        XCTAssertFalse(r.local.whatsappRepliesAskAgain)
        XCTAssertTrue(r.local.whatsappSmartReplies)
    }

    func testRepliesAreClearedAtSignOut() async throws {
        let r = rig()
        r.model.whatsapp.setSmartReplies(true)
        r.model.whatsapp.clear()
        XCTAssertFalse(r.model.whatsapp.smartReplies)
        r.local.whatsappSmartReplies = true
        r.local.clearAccountState()
        XCTAssertFalse(r.local.whatsappSmartReplies)
    }

    // MARK: Helpers

    func rig(outbox: [WhatsAppOutboxEntry] = []) -> ModelRig {
        let r = ModelRig(enrolled: true, outbox: outbox)
        r.model.whatsapp.wait = { _ in }
        r.model.whatsapp.ownerCheck = { _ in .passed }
        r.model.whatsapp.setForeground(true)
        return r
    }

    func linked(_ r: ModelRig, status: String? = nil) async {
        if let status {
            r.transport.answer("GET /v1/whatsapp/status", body: status)
        } else {
            r.transport.answer("GET /v1/whatsapp/status", fixture: "whatsapp_status.json")
        }
        r.transport.answer("GET /v1/whatsapp/chats", fixture: "whatsapp_chats_response.json")
        r.transport.answer("GET /v1/whatsapp/changes", body: WhatsAppModelTests.changes())
        await r.model.whatsapp.refresh()
        await r.settle()
    }

    /// Anna's chat open, from the fixture's page with the photo's `photo_available` as given
    /// and `extra` messages after it.
    func openAnna(_ r: ModelRig, photoAvailable: Bool?, extra: [[String: Any]] = [], settle: Bool = true) async {
        var page = try! JSONSerialization.jsonObject(with: try! Repo.fixture("whatsapp_messages_response.json")) as! [String: Any]
        var list = page["messages"] as! [[String: Any]]
        for i in list.indices where list[i]["message_id"] as? String == Self.boat {
            list[i]["photo_available"] = photoAvailable
        }
        page["messages"] = extra + list
        r.transport.answer("GET /v1/whatsapp/chats/\(Self.anna)/messages", body: String(decoding: try! JSONSerialization.data(withJSONObject: page), as: UTF8.self))
        r.transport.answer("POST /v1/whatsapp/chats/\(Self.anna)/read", fixture: "whatsapp_chat_response.json")
        r.transport.answer("GET /v1/whatsapp/status", fixture: "whatsapp_status.json")
        r.model.whatsapp.open(Self.anna)
        if settle { await r.settle() }
    }

    func count(_ r: ModelRig, _ path: String) -> Int { r.paths().filter { $0.hasPrefix(path) }.count }

    func bubble(_ wa: WhatsAppModel, _ id: String) -> WhatsAppBubble? {
        let calendar = SMSCalendar(timeZone: TimeZone(identifier: "UTC")!, today: date("2026-12-19T12:00:00Z"))
        for item in wa.thread(Self.anna, names: .none, calendar: calendar) {
            if case .bubble(let b) = item, b.id == id { return b }
        }
        return nil
    }

    func photoState(_ wa: WhatsAppModel, _ id: String) -> WhatsAppBubblePhoto.State? { bubble(wa, id)?.photo?.state }

    /// A JPEG's start with only a frame header: enough for the rules, never decoded here.
    static func jpeg(width: Int, height: Int, progressive: Bool = false) -> Data {
        var d: [UInt8] = [0xFF, 0xD8, 0xFF, 0xE0, 0x00, 0x10, 0x4A, 0x46, 0x49, 0x46, 0x00, 0x01, 0x01, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00]
        d += [0xFF, progressive ? 0xC2 : 0xC0, 0x00, 0x11, 0x08, UInt8(height >> 8), UInt8(height & 0xFF), UInt8(width >> 8), UInt8(width & 0xFF), 0x03]
        d += [0x01, 0x22, 0x00, 0x02, 0x11, 0x01, 0x03, 0x11, 0x01]
        d += [0xFF, 0xD9]
        return Data(d)
    }

    /// Link's answer to a photo send: acknowledged, with its photo held.
    static func sent(_ id: String, caption: String?) throws -> String {
        var m: [String: Any] = [
            "message_id": id, "chat_id": anna, "version": 1, "direction": "outbound", "kind": "photo", "status": "sent",
            "origin": "link", "created_at": "2026-12-19T09:50:00Z", "photo_available": true,
        ]
        if let caption { m["text"] = caption }
        return String(decoding: try JSONSerialization.data(withJSONObject: ["message": m]), as: UTF8.self)
    }

    static func message(
        _ id: String, version: Int, created: String = "2026-12-18T21:04:00Z", text: String? = "x", kind: String = "text", outbound: Bool = false,
        revoked: Bool = false
    ) throws -> [String: Any] {
        if id == boat {
            let page = try JSONSerialization.jsonObject(with: try Repo.fixture("whatsapp_messages_response.json")) as! [String: Any]
            var m = (page["messages"] as! [[String: Any]]).first { $0["message_id"] as? String == boat }!
            m["version"] = version
            if revoked {
                m["revoked"] = true
                m["text"] = nil
                m["photo_available"] = nil
            }
            return m
        }
        var m: [String: Any] = [
            "message_id": id, "chat_id": anna, "version": version, "direction": outbound ? "outbound" : "inbound", "kind": kind,
            "status": outbound ? "sent" : "received", "created_at": created,
        ]
        if let text { m["text"] = text }
        if outbound { m["origin"] = "link" }
        return m
    }

    static func changes(messages: [[String: Any]]) throws -> String {
        let c: [String: Any] = [
            "chats": [], "messages": messages, "removed_chat_ids": [], "removed_message_ids": [], "cursor": WhatsAppModelTests.cursor, "more": false,
        ]
        return String(decoding: try JSONSerialization.data(withJSONObject: c), as: UTF8.self)
    }
}
