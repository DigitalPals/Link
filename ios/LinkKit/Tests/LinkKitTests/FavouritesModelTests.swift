import Foundation
import XCTest
@testable import LinkKit

private let anna = "+31612345678"
private let work = "+31201234567"
private let bram = "+31687654321"
private let kim = "+31612884410"
private let shop = "+31301234567"

private func list(_ numbers: [String], _ version: Int64) -> String {
    String(decoding: try! LinkJSON.encode(FavouritesResponse(numbers: numbers, version: version)), as: UTF8.self)
}

private func error(_ code: String, field: String? = nil) -> String {
    field.map { #"{"error":{"code":"\#(code)","message":"x","field":"\#($0)"}}"# } ?? #"{"error":{"code":"\#(code)","message":"x"}}"#
}

@MainActor
final class FavouritesModelTests: XCTestCase {
    /// The PUTs the model sent, as the server read them.
    func puts(_ r: ModelRig) throws -> [FavouritesPutRequest] {
        try r.transport.requests.filter { $0.method == "PUT" && $0.url.path == "/v1/favourites" }
            .map { try LinkJSON.decode(FavouritesPutRequest.self, from: $0.body ?? Data()) }
    }

    func testLoadsTheListAndKeepsItForOffline() async {
        let r = ModelRig(enrolled: true)
        let f = r.model.favourites
        XCTAssertNil(f.version)
        XCTAssertFalse(f.editable, "nothing to change before the first list")
        r.transport.answer("GET /v1/favourites", fixture: "favourites_response.json")
        await f.reload()
        XCTAssertEqual(f.numbers, [anna, work, bram])
        XCTAssertEqual(f.version, 7)
        XCTAssertTrue(f.loaded)
        XCTAssertTrue(f.editable)
        XCTAssertEqual(r.favourites.load(), FavouritesResponse(numbers: [anna, work, bram], version: 7), "kept in app-private storage")
        XCTAssertTrue(f.contains("06 12 34 56 78"), "any way of writing the number")
        XCTAssertEqual(f.favourite(for: "020-1234567"), work)

        // The next launch, out of reach: the kept list calls; changing it can't.
        let later = ModelRig(enrolled: true, favourites: FavouritesResponse(numbers: [anna, work, bram], version: 7))
        XCTAssertEqual(later.model.favourites.numbers, [anna, work, bram])
        XCTAssertEqual(later.model.favouriteTiles.map(\.label), ["06 1234 5678", "020 123 4567", "06 8765 4321"])
        await later.model.favourites.reload()
        XCTAssertTrue(later.model.favourites.offline)
        XCTAssertFalse(later.model.favouritesEditable)
        XCTAssertEqual(later.model.favourites.change(.add(kim)), "Can't reach the Link server.")
        XCTAssertEqual(later.model.favourites.error, "Can't reach the Link server.")
        XCTAssertEqual(later.model.favourites.numbers, [anna, work, bram])
        XCTAssertEqual(later.transport.requests.count, 1, "nothing sent")
    }

    func testSignOutErasesTheList() async {
        let r = ModelRig(enrolled: true, favourites: FavouritesResponse(numbers: [anna], version: 3))
        XCTAssertEqual(r.model.favourites.numbers, [anna])
        r.model.signOutHere()
        XCTAssertEqual(r.model.favourites.numbers, [])
        XCTAssertNil(r.model.favourites.version)
        XCTAssertNil(r.favourites.load(), "the kept list is erased")
    }

    func testAChangeShowsAtOnceAndIsSentWithItsVersion() async throws {
        let r = ModelRig(enrolled: true)
        r.transport.answer("GET /v1/favourites", fixture: "favourites_response.json")
        await r.model.favourites.reload()
        let gate = Gate()
        r.transport.hold("PUT /v1/favourites", until: gate)
        r.transport.answer("PUT /v1/favourites", body: list([work, anna, bram], 8))
        XCTAssertNil(r.model.favourites.change(.move(work, to: 0)))
        XCTAssertEqual(r.model.favourites.numbers, [work, anna, bram], "shown before the server answers")
        XCTAssertTrue(r.model.favourites.saving)
        gate.release()
        await r.settle()
        XCTAssertFalse(r.model.favourites.saving)
        XCTAssertEqual(r.model.favourites.version, 8)
        XCTAssertEqual(r.favourites.load()?.version, 8)
        let sent = try XCTUnwrap(r.transport.requests.last?.body)
        try assertSameJSON(sent, try Repo.fixture("favourites_put_request.json"), "the contract's request")
    }

    /// The other phone changed the list meanwhile: read it again and make the one change on
    /// what it left.
    func testA409ReadsTheListAgainAndMakesTheChangeAgain() async throws {
        let r = ModelRig(enrolled: true)
        r.transport.answer("GET /v1/favourites", body: list([anna, work], 7))
        await r.model.favourites.reload()
        r.transport.answer("PUT /v1/favourites", status: 409, fixture: "error_favourites_changed.json")
        r.transport.answer("GET /v1/favourites", body: list([bram, anna, work], 9))
        r.transport.answer("PUT /v1/favourites", body: list([bram, anna, work, kim], 10))
        XCTAssertNil(r.model.toggleFavourite("06 1288 4410"))
        XCTAssertEqual(r.model.favourites.numbers, [anna, work, kim])
        await r.settle()
        let sent = try puts(r)
        XCTAssertEqual(sent, [
            FavouritesPutRequest(numbers: [anna, work, kim], version: 7),
            FavouritesPutRequest(numbers: [bram, anna, work, kim], version: 9),
        ])
        XCTAssertEqual(r.model.favourites.numbers, [bram, anna, work, kim])
        XCTAssertEqual(r.model.favourites.version, 10)
        XCTAssertNil(r.model.favourites.error)
    }

    /// A move made again moves the same number to the same place on the new list; a removal
    /// of a number the other phone removed already sends nothing.
    func testReappliedMovesAndRemovals() async throws {
        let r = ModelRig(enrolled: true)
        r.transport.answer("GET /v1/favourites", body: list([anna, work, bram], 7))
        await r.model.favourites.reload()
        r.transport.answer("PUT /v1/favourites", status: 409, fixture: "error_favourites_changed.json")
        r.transport.answer("GET /v1/favourites", body: list([anna, work, bram, shop], 8))
        r.transport.answer("PUT /v1/favourites", body: list([bram, anna, work, shop], 9))
        r.model.favourites.change(.move(bram, to: 0))
        await r.settle()
        XCTAssertEqual(try puts(r).last, FavouritesPutRequest(numbers: [bram, anna, work, shop], version: 8))
        XCTAssertEqual(r.model.favourites.numbers, [bram, anna, work, shop])

        r.transport.answer("PUT /v1/favourites", status: 409, fixture: "error_favourites_changed.json")
        r.transport.answer("GET /v1/favourites", body: list([anna, work, shop], 10))
        r.model.favourites.change(.remove(bram))
        await r.settle()
        XCTAssertEqual(try puts(r).count, 3, "gone already: not sent again")
        XCTAssertEqual(r.model.favourites.numbers, [anna, work, shop])
        XCTAssertEqual(r.model.favourites.version, 10)
    }

    func testItGivesUpAfterThreeConflicts() async throws {
        let r = ModelRig(enrolled: true)
        r.transport.answer("GET /v1/favourites", body: list([anna], 1))
        await r.model.favourites.reload()
        for v in 2...4 {
            r.transport.answer("PUT /v1/favourites", status: 409, fixture: "error_favourites_changed.json")
            r.transport.answer("GET /v1/favourites", body: list([anna], Int64(v)))
        }
        r.model.favourites.change(.add(work))
        await r.settle()
        XCTAssertEqual(try puts(r).map(\.version), [1, 2, 3])
        XCTAssertEqual(r.model.favourites.error, FavouritesModel.busy)
        XCTAssertEqual(r.model.favourites.numbers, [anna], "back to the server's list")
    }

    func testRefusalsPutTheListBack() async {
        let r = ModelRig(enrolled: true)
        r.transport.answer("GET /v1/favourites", body: list([anna], 1))
        await r.model.favourites.reload()
        // Checked here first: nothing is sent.
        XCTAssertEqual(r.model.favourites.change(.add("112")), "Emergency numbers can't be called from Link.")
        XCTAssertEqual(r.model.favourites.change(.add("0900 123 4567")), "Premium-rate numbers can't be called from Link.")
        XCTAssertNil(r.model.favourites.change(.add("06 12 34 56 78")), "already a favourite: nothing to do")
        XCTAssertEqual(r.transport.requests.count, 1)

        // The server refuses what this phone took.
        r.transport.answer("PUT /v1/favourites", status: 422, body: error("number_not_allowed", field: "favourites[1].number"))
        XCTAssertNil(r.model.favourites.change(.add(work)))
        XCTAssertEqual(r.model.favourites.numbers, [anna, work])
        await r.settle()
        XCTAssertEqual(r.model.favourites.numbers, [anna])
        XCTAssertEqual(r.model.favourites.error, "This number can't be called from Link.")
        XCTAssertFalse(r.model.favourites.offline)

        // Out of reach while sending: the list goes back, and editing stops.
        r.transport.fail("PUT /v1/favourites", TransportError.unreachable("timed out"))
        r.model.favourites.change(.add(work))
        await r.settle()
        XCTAssertEqual(r.model.favourites.numbers, [anna])
        XCTAssertTrue(r.model.favourites.offline)
        XCTAssertFalse(r.model.favourites.editable)

        // A full list.
        let full = (0..<24).map { String(format: "+316123456%02d", $0) }
        let f = ModelRig(enrolled: true, favourites: FavouritesResponse(numbers: full, version: 5))
        XCTAssertEqual(f.model.favourites.change(.add(work)), "Favourites are full: 24 numbers at most.")
    }

    func testChangesQueueOneAtATime() async throws {
        let r = ModelRig(enrolled: true)
        r.transport.answer("GET /v1/favourites", body: list([anna], 1))
        await r.model.favourites.reload()
        r.transport.answer("PUT /v1/favourites", body: list([anna, work], 2))
        r.transport.answer("PUT /v1/favourites", body: list([anna, work, bram], 3))
        r.model.favourites.change(.add(work))
        r.model.favourites.change(.add(bram))
        XCTAssertEqual(r.model.favourites.numbers, [anna, work, bram])
        await r.settle()
        XCTAssertEqual(try puts(r), [FavouritesPutRequest(numbers: [anna, work], version: 1), FavouritesPutRequest(numbers: [anna, work, bram], version: 2)])
        XCTAssertEqual(r.model.favourites.version, 3)
    }

    func testEventsAndReconnectsReadTheListAgain() async {
        let r = ModelRig(enrolled: true)
        r.transport.answer("GET /v1/favourites", body: list([anna], 7))
        await r.model.favourites.reload()
        r.model.favouritesChanged(version: 7)
        await r.settle()
        XCTAssertEqual(r.transport.requests.count, 1, "the version it has: nothing to read")
        r.transport.answer("GET /v1/favourites", body: list([anna, work], 8))
        r.model.favouritesChanged(version: 8)
        await r.settle()
        XCTAssertEqual(r.model.favourites.numbers, [anna, work])

        r.transport.answer("GET /v1/sms/messages", body: #"{"status":"ready","messages":[]}"#)
        r.transport.answer("GET /v1/favourites", body: list([work], 9))
        r.model.streamConnected()
        await r.settle()
        XCTAssertEqual(r.model.favourites.numbers, [work])

        let out = ModelRig()
        out.model.favouritesChanged(version: 3)
        await out.settle()
        XCTAssertEqual(out.transport.requests.count, 0, "signed out: nothing")
    }

    func testUnauthorizedSignsOut() async {
        let r = ModelRig(enrolled: true)
        r.transport.answer("GET /v1/favourites", status: 401, body: error("unauthorized"))
        await r.model.favourites.reload()
        await r.settle()
        XCTAssertFalse(r.model.enrolled)
        XCTAssertTrue(r.model.signedOutByServer)
    }
}

// MARK: - The model's people helpers

@MainActor
final class PeopleModelTests: XCTestCase {
    let book = [
        ContactCard(id: "a", name: "Anna de Vries", givenName: "Anna", phones: [ContactPhone("06 12 34 56 78", label: "Mobile"), ContactPhone("020 123 4567", label: "Work")]),
        ContactCard(id: "b", name: "Bram Jansen", givenName: "Bram", phones: [ContactPhone("+31 (0)6 87654321", label: "Mobile")]),
        ContactCard(id: "z", name: "Zoë Smit", phones: [ContactPhone("112", label: "Emergency")]),
    ]

    func rig() async -> ModelRig {
        let r = ModelRig(enrolled: true, favourites: FavouritesResponse(numbers: [bram], version: 2))
        r.contacts.book = book
        r.contacts.build()
        let history = HistoryResponse(entries: [
            HistoryEntry(callId: "c1", direction: "inbound", outcome: "missed", endReason: "caller_cancelled",
                         remote: RemoteParty(number: anna, presentation: "allowed"), startedAt: "2026-12-10T20:04:00Z", endedAt: "2026-12-10T20:04:24Z"),
            HistoryEntry(callId: "c2", direction: "inbound", outcome: "missed", endReason: "caller_cancelled",
                         remote: RemoteParty(number: shop, presentation: "allowed"), startedAt: "2026-12-10T19:00:00Z", endedAt: "2026-12-10T19:00:24Z"),
            HistoryEntry(callId: "c3", direction: "inbound", outcome: "missed", endReason: "caller_cancelled",
                         remote: RemoteParty(number: shop, presentation: "allowed"), startedAt: "2026-12-09T19:00:00Z", endedAt: "2026-12-09T19:00:24Z"),
        ])
        r.transport.answer("GET /v1/history", body: String(decoding: try! LinkJSON.encode(history), as: UTF8.self))
        await r.model.refreshRecents()
        let texts = SMSMessagesResponse(status: "ready", messages: [
            SMSMessage(messageId: "m1", direction: "inbound", status: "received", peer: work, body: "Ben er om 8 uur",
                       createdAt: "2026-12-10T19:58:00Z", updatedAt: "2026-12-10T19:58:00Z"),
        ])
        r.transport.answer("GET /v1/sms/messages", body: String(decoding: try! LinkJSON.encode(texts), as: UTF8.self))
        await r.model.sms.reload()
        return r
    }

    func testSearchAndTheKeypadsSuggestions() async {
        let r = await rig()
        XCTAssertEqual(r.model.search("an").map(\.title), ["Anna de Vries"])
        XCTAssertEqual(r.model.search("06").map(\.kind), [.favourite, .contact])
        XCTAssertEqual(r.model.search("030").map(\.title), ["030 123 4567"], "a number from Recents that isn't a contact")
        XCTAssertEqual(r.model.keypadSuggestions("0"), [], "from two digits")
        XCTAssertEqual(r.model.keypadSuggestions("06").map(\.title), ["Bram Jansen", "Anna de Vries"])
        XCTAssertEqual(r.model.keypadSuggestions("12").map(\.label), ["Mobile", "Work", "Emergency"], "at most three, a row per number")
        XCTAssertEqual(r.model.recipientSuggestions("anna").map(\.dialable), [anna, work])
        XCTAssertEqual(r.model.favouriteTiles.map(\.label), ["Bram"])
    }

    func testSuggestedFavouritesLeaveOutTheFavourites() async {
        let r = await rig()
        XCTAssertEqual(r.model.suggestedFavourites().map(\.number), [shop, anna, work])
        XCTAssertEqual(r.model.suggestedFavourites().first?.activity, "2 calls")
    }

    func testAPersonPage() async throws {
        let r = await rig()
        let cal = RecentsCalendar(timeZone: TimeZone(identifier: "Europe/Amsterdam")!, today: date("2026-12-10T20:30:00Z"))
        let page = try XCTUnwrap(r.model.person(.contact("a"), calendar: cal))
        XCTAssertEqual(page.title, "Anna de Vries")
        XCTAssertEqual(page.numbers.map(\.shown), ["06 1234 5678", "020 123 4567"])
        XCTAssertEqual(page.numbers.map(\.label), ["Mobile", "Work"])
        XCTAssertEqual(page.timeline.map(\.id), ["c1", "m1"])
        XCTAssertEqual(page.timeline.map(\.detail), ["Mobile", "Text received · Work"])
        XCTAssertEqual(page.main?.dialable, anna)

        // A contact's "+31 (0)6 …" calls, and is the favourite.
        let bramPage = try XCTUnwrap(r.model.person(.number(bram), calendar: cal))
        XCTAssertEqual(bramPage.ref, .contact("b"), "a number that's a contact opens the contact")
        XCTAssertEqual(bramPage.numbers.first?.callable, true)
        XCTAssertEqual(bramPage.numbers.first?.favourite, true)

        // A number that isn't a contact, and one Link can't call.
        let shopPage = try XCTUnwrap(r.model.person(.number(shop), calendar: cal))
        XCTAssertNil(shopPage.name)
        XCTAssertEqual(shopPage.title, "030 123 4567")
        XCTAssertEqual(shopPage.timeline.map(\.id), ["c2", "c3"])
        XCTAssertEqual(shopPage.numbers.first?.label, "Landline")
        let zoe = try XCTUnwrap(r.model.person(.contact("z"), calendar: cal))
        XCTAssertEqual(zoe.numbers.first?.refusal, .emergency)
        XCTAssertNil(r.model.person(.contact("gone"), calendar: cal), "a contact that's gone")

        // Starring from the page.
        r.transport.answer("PUT /v1/favourites", body: list([bram, anna], 3))
        XCTAssertNil(r.model.toggleFavourite(page.main!.dialable))
        await r.settle()
        XCTAssertEqual(r.model.person(.contact("a"), calendar: cal)?.numbers.map(\.favourite), [true, false])
    }
}
