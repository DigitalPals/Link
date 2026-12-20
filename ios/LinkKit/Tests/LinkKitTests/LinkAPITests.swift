import Foundation
import XCTest
@testable import LinkKit

final class LinkAPITests: XCTestCase {
    let callId = "3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70"
    let transport = FakeTransport()

    func api(token: String? = "tok") -> LinkAPI {
        LinkAPI(baseURL: URL(string: "https://10.42.0.40:8443/")!, transport: transport, token: { token })
    }

    func testSendsTokenAndIdempotencyKey() async throws {
        transport.answer("POST /v1/calls", status: 201, fixture: "place_call_response.json")
        let r = try await api().placeCall(to: "020 123 4567", idempotencyKey: "key-1")
        XCTAssertTrue(r.join.extension.hasPrefix("attach"))
        let req = try XCTUnwrap(transport.requests.first)
        XCTAssertEqual(req.method, "POST")
        XCTAssertEqual(req.url.absoluteString, "https://10.42.0.40:8443/v1/calls")
        XCTAssertEqual(req.headers["Authorization"], "Bearer tok")
        XCTAssertEqual(req.headers["Idempotency-Key"], "key-1")
        XCTAssertEqual(req.headers["Content-Type"], "application/json")
        XCTAssertEqual(String(decoding: req.body ?? Data(), as: UTF8.self), #"{"to":"020 123 4567"}"#)
    }

    func testCallActionsUseTheCallPath() async throws {
        transport.answer("POST /v1/calls/\(callId)/answer", fixture: "answer_response.json")
        transport.answer("POST /v1/calls/\(callId)/decline", fixture: "decline_response.json")
        transport.answer("GET /v1/calls/\(callId)", fixture: "call_inbound_ringing.json")
        let answered = try await api().answer(callId)
        XCTAssertEqual(answered.join?.extension, "attach0f1e2d3c4b5a69788796a5b4c3d2e1f0")
        _ = try await api().decline(callId)
        let view = try await api().call(callId)
        XCTAssertEqual(view.callId, callId)
        XCTAssertEqual(transport.requests.map(\.method), ["POST", "POST", "GET"])
        XCTAssertEqual(transport.requests.prefix(2).map { String(decoding: $0.body ?? Data(), as: UTF8.self) }, ["{}", "{}"], "no ring: as before rings")
    }

    /// The ring the person acted on goes in the body (contract 4.2, "Rings").
    func testAnswerAndDeclineNameTheRing() async throws {
        transport.answer("POST /v1/calls/\(callId)/answer", fixture: "answer_response.json")
        transport.answer("POST /v1/calls/\(callId)/decline", fixture: "decline_response.json")
        transport.answer("POST /v1/calls/\(callId)/assistant", fixture: "assistant_response.json")
        _ = try await api().answer(callId, ring: 2)
        _ = try await api().decline(callId, ring: 1)
        _ = try await api().sendToAssistant(callId, AssistantRequest(firstName: nil, ring: 1))
        XCTAssertEqual(
            transport.requests.map { String(decoding: $0.body ?? Data(), as: UTF8.self) }, [#"{"ring":2}"#, #"{"ring":1}"#, #"{"ring":1}"#]
        )
        XCTAssertEqual(transport.requests.map { $0.headers["Content-Type"] }, Array(repeating: "application/json", count: 3))
    }

    func testRingReport() async throws {
        transport.answer("POST /v1/calls/\(callId)/ring-report", status: 204)
        let report = RingReport(ring: 2, source: "view", event: "callkit_shown", receivedAtMs: 1796936645123, elapsedMs: 9)
        try await api().reportRing(callId, report)
        let req = try XCTUnwrap(transport.requests.first)
        XCTAssertEqual(req.headers["Authorization"], "Bearer tok")
        XCTAssertEqual(try LinkJSON.decode(RingReport.self, from: req.body ?? Data()), report)
    }

    /// The quality report: the owner's token, the body as the contract has it, `204`, briefly.
    func testQualityReport() async throws {
        transport.answer("POST /v1/calls/\(callId)/quality", status: 204)
        try await api().reportQuality(callId, CallQualityReportTests.sample)
        let req = try XCTUnwrap(transport.requests.first)
        XCTAssertEqual(req.method, "POST")
        XCTAssertEqual(req.url.absoluteString, "https://10.42.0.40:8443/v1/calls/\(callId)/quality")
        XCTAssertEqual(req.headers["Authorization"], "Bearer tok")
        XCTAssertEqual(req.headers["Content-Type"], "application/json")
        XCTAssertEqual(req.timeout, LinkAPI.qualityTimeout)
        try assertSameJSON(req.body ?? Data(), Data(CallQualityReportTests.sampleJSON.utf8), "quality body")
        // Refused: the contract's code. An id that isn't Link's never leaves the phone.
        transport.answer("POST /v1/calls/\(callId)/quality", status: 404, body: #"{"error":{"code":"not_found","message":"x"}}"#)
        do {
            try await api().reportQuality(callId, CallQualityReportTests.sample)
            XCTFail("expected 404")
        } catch let e as APIError {
            XCTAssertEqual(e.code, "not_found")
        }
        do {
            try await api().reportQuality("local-1", CallQualityReportTests.sample)
            XCTFail("expected a refusal before sending")
        } catch let e as APIError {
            XCTAssertEqual(e.code, "invalid_call_id")
        }
        XCTAssertEqual(transport.requests.count, 2)
    }

    func testErrorsCarryTheContractCode() async {
        transport.answer("POST /v1/calls", status: 429, fixture: "error_rate_limited.json")
        do {
            _ = try await api().placeCall(to: "0201234567", idempotencyKey: "k")
            XCTFail("expected 429")
        } catch let e as APIError {
            XCTAssertEqual(e.httpStatus, 429)
            XCTAssertEqual(e.code, "rate_limited")
            XCTAssertNotNil(e.retryAfterS)
            XCTAssertFalse((e as Error).isNetworkFailure)
        } catch { XCTFail("\(error)") }

        transport.answer("GET /v1/health", status: 503, body: "not json", headers: ["retry-after": "7"])
        do {
            _ = try await api().health()
            XCTFail("expected 503")
        } catch let e as APIError {
            XCTAssertEqual(e.code, "http_503")
            XCTAssertEqual(e.retryAfterS, 7)
        } catch { XCTFail("\(error)") }
    }

    func testNetworkFailuresAndPinMismatch() {
        XCTAssertTrue(TransportError.unreachable("x").isNetworkFailure)
        XCTAssertTrue(URLError(.timedOut).isNetworkFailure)
        XCTAssertTrue(TransportError.pinMismatch.isPinMismatch)
        XCTAssertFalse(TransportError.pinMismatch.isNetworkFailure)
        XCTAssertFalse(APIError(httpStatus: 401, code: "unauthorized").isNetworkFailure)
        XCTAssertFalse(CancellationError().isNetworkFailure)
    }

    func testHistoryPagesWithTheCursor() async throws {
        transport.answer("GET /v1/history", fixture: "history_response.json")
        _ = try await api().history(limit: 100, before: "abc")
        let url = try XCTUnwrap(transport.requests.first?.url)
        let q = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems ?? []
        XCTAssertEqual(url.path, "/v1/history")
        XCTAssertEqual(q.first { $0.name == "limit" }?.value, "100")
        XCTAssertEqual(q.first { $0.name == "before" }?.value, "abc")
    }

    func testRefusesCallIdsThatAreNotUuids() async {
        do {
            _ = try await api().answer("../devices/self")
            XCTFail("expected a refusal")
        } catch {}
        XCTAssertTrue(transport.requests.isEmpty, "nothing may be sent")
    }

    func testNoTokenMeansUnauthorizedWithoutSending() async {
        do {
            _ = try await api(token: nil).deviceSelf()
            XCTFail("expected 401")
        } catch let e as APIError {
            XCTAssertEqual(e.httpStatus, 401)
        } catch { XCTFail("\(error)") }
        XCTAssertTrue(transport.requests.isEmpty)
    }

    func testEnrollAndHealthSendNoToken() async throws {
        transport.answer("GET /v1/health", fixture: "health.json")
        transport.answer("POST /v1/enroll", status: 201, fixture: "enroll_response.json")
        _ = try await api(token: nil).health()
        _ = try await api(token: nil).enroll(EnrollRequest(code: "ABCDEFGHJKMN", deviceName: "iPhone", appVersion: "0.1.0 (1)", push: nil))
        XCTAssertEqual(transport.requests.map { $0.headers["Authorization"] }, [nil, nil])
    }

    func testRegisterPushAndRevoke() async throws {
        transport.answer("PUT /v1/devices/self/push", fixture: "device_view.json")
        transport.answer("DELETE /v1/devices/self", status: 204)
        _ = try await api().registerPush(.voip(token: "abcd", environment: .sandbox))
        try await api().revokeSelf()
        let body = try XCTUnwrap(transport.requests.first?.body)
        let json = try XCTUnwrap(JSONSerialization.jsonObject(with: body) as? [String: String])
        XCTAssertEqual(json, ["provider": "apns_voip", "token": "abcd", "environment": "sandbox"])
        XCTAssertEqual(transport.requests.last?.method, "DELETE")
    }

    // MARK: Event stream

    func testEventStreamDecodesEvents() async throws {
        let hello = String(decoding: try JSONSerialization.data(withJSONObject: try JSONSerialization.jsonObject(with: try Repo.fixture("hello_event.json"))), as: UTF8.self)
        let call = String(decoding: try JSONSerialization.data(withJSONObject: try JSONSerialization.jsonObject(with: try Repo.fixture("call_inbound_answered_elsewhere.json"))), as: UTF8.self)
        transport.stream(lines: [
            "id: 1", "event: hello", "data: \(hello)", "",
            ": ping", "",
            "id: 2", "event: call", "data: \(call)", "",
            "id: 3", "event: something_new", "data: {}", "",
        ], thenFail: nil)
        var items: [StreamItem] = []
        do {
            for try await item in api().events() { items.append(item) }
            XCTFail("the stream ends by throwing")
        } catch {
            XCTAssertTrue(error.isNetworkFailure, "\(error)")
        }
        XCTAssertEqual(items.count, 3)
        XCTAssertEqual(items.first, .connected)
        guard case .event(.hello(let h)) = items[1], case .event(.call(let c)) = items[2] else { return XCTFail("\(items)") }
        XCTAssertEqual(h.activeCalls.first?.remote.number, "+31201234567")
        XCTAssertEqual(c.deviceValue, .answeredElsewhere)
        let req = try XCTUnwrap(transport.requests.first)
        XCTAssertEqual(req.url.path, "/v1/events")
        XCTAssertEqual(req.headers["Accept"], "text/event-stream")
        XCTAssertEqual(req.timeout, 45)
    }

    func testEventStreamRefusalIsAnAPIError() async {
        transport.stream(status: 401, lines: [], errorBody: #"{"error":{"code":"unauthorized","message":"x"}}"#)
        do {
            for try await _ in api().events() {}
            XCTFail("expected 401")
        } catch let e as APIError {
            XCTAssertEqual(e.httpStatus, 401)
            XCTAssertEqual(e.code, "unauthorized")
        } catch { XCTFail("\(error)") }
    }

    func testSSEParser() {
        var p = SSEParser()
        XCTAssertNil(p.feed("id: 7"))
        XCTAssertNil(p.feed("event: call"))
        XCTAssertNil(p.feed("data: {\"a\":1}"))
        XCTAssertEqual(p.feed(""), SSEEvent(id: "7", event: "call", data: "{\"a\":1}"))
        XCTAssertNil(p.feed(""), "a blank line alone is no event")
        XCTAssertNil(p.feed(": ping"))
        XCTAssertNil(p.feed(""))
        XCTAssertNil(p.feed("data:one"))
        XCTAssertNil(p.feed("data: two"))
        XCTAssertEqual(p.feed(""), SSEEvent(id: nil, event: "message", data: "one\ntwo"))
    }

    func testLineSplitterKeepsEmptyLines() {
        var s = LineSplitter()
        var lines: [String] = []
        for b in Array("event: a\r\ndata: é\n\n: ping\n\npartial".utf8) {
            if let l = s.feed(b) { lines.append(l) }
        }
        XCTAssertEqual(lines, ["event: a", "data: é", "", ": ping", ""])
    }
}

final class FavouritesAPITests: XCTestCase {
    let transport = FakeTransport()

    func api() -> LinkAPI {
        LinkAPI(baseURL: URL(string: "https://10.42.0.40:8443/")!, transport: transport, token: { "tok" })
    }

    func testReadsAndReplacesTheList() async throws {
        transport.answer("GET /v1/favourites", fixture: "favourites_response.json")
        transport.answer("PUT /v1/favourites", body: #"{"favourites":[{"number":"+31201234567"},{"number":"+31612345678"},{"number":"+31687654321"}],"version":8}"#)
        let got = try await api().favourites()
        XCTAssertEqual(got.version, 7)
        let put = try await api().putFavourites(FavouritesPutRequest(numbers: ["+31201234567", "+31612345678", "+31687654321"], version: 7))
        XCTAssertEqual(put.version, 8)
        XCTAssertEqual(put.numbers.first, "+31201234567")
        let get = transport.requests[0]
        XCTAssertEqual(get.method, "GET")
        XCTAssertEqual(get.url.absoluteString, "https://10.42.0.40:8443/v1/favourites")
        XCTAssertEqual(get.headers["Authorization"], "Bearer tok")
        let req = transport.requests[1]
        XCTAssertEqual(req.method, "PUT")
        XCTAssertEqual(req.url.path, "/v1/favourites")
        XCTAssertEqual(req.headers["Content-Type"], "application/json")
        try assertSameJSON(req.body ?? Data(), try Repo.fixture("favourites_put_request.json"), "the request is the fixture's")
    }

    func testAChangedListIsA409() async {
        transport.answer("PUT /v1/favourites", status: 409, fixture: "error_favourites_changed.json")
        do {
            _ = try await api().putFavourites(FavouritesPutRequest(numbers: [], version: 3))
            XCTFail("expected 409")
        } catch let e as APIError {
            XCTAssertEqual(e.httpStatus, 409)
            XCTAssertEqual(e.code, "favourites_changed")
        } catch { XCTFail("\(error)") }
    }

    func testTheStreamCarriesTheVersion() async throws {
        transport.stream(lines: ["id: 4", "event: favourites", #"data: {"version":12}"#, ""])
        var items: [StreamItem] = []
        do {
            for try await item in api().events() { items.append(item) }
        } catch {}
        XCTAssertEqual(items, [.connected, .event(.favourites(FavouritesEvent(version: 12)))])
    }
}
