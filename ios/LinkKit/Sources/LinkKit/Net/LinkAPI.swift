import Foundation

/// A non-2xx answer from the call service (contract section 7). Apps switch on `code`.
public struct APIError: Error, Sendable, Equatable, CustomStringConvertible {
    public var httpStatus: Int
    public var code: String
    public var field: String?
    public var retryAfterS: Int?

    public init(httpStatus: Int, code: String, field: String? = nil, retryAfterS: Int? = nil) {
        self.httpStatus = httpStatus
        self.code = code
        self.field = field
        self.retryAfterS = retryAfterS
    }

    public var description: String { "call service answered \(httpStatus) \(code)" }

    /// Builds the error from a response; the body may be empty or not JSON.
    public static func from(status: Int, headers: [String: String], body: Data) -> APIError {
        let decoded = try? LinkJSON.decode(ErrorResponse.self, from: body).error
        let retryHeader = headers.first { $0.key.lowercased() == "retry-after" }.flatMap { Int($0.value.trimmingCharacters(in: .whitespaces)) }
        return APIError(
            httpStatus: status,
            code: decoded?.code ?? "http_\(status)",
            field: decoded?.field,
            retryAfterS: decoded?.retryAfterS ?? retryHeader
        )
    }
}

/// Failures below HTTP, as the transports report them.
public enum TransportError: Error, Sendable, Equatable {
    /// The server presented a key other than the enrolled pin. Never retried.
    case pinMismatch
    /// No answer: offline, timed out, refused, TLS failure other than the pin.
    case unreachable(String)
}

extension Error {
    public var isPinMismatch: Bool { (self as? TransportError) == .pinMismatch }

    /// Network trouble rather than an answer from the server.
    public var isNetworkFailure: Bool {
        if case .unreachable = self as? TransportError { return true }
        return !(self is APIError) && !isPinMismatch && !(self is CancellationError) && !(self is DecodingError)
    }
}

public struct HTTPRequest: Sendable, Equatable {
    public var method: String
    public var url: URL
    public var headers: [String: String]
    public var body: Data?
    /// Seconds without data before the request fails.
    public var timeout: TimeInterval

    public init(method: String, url: URL, headers: [String: String] = [:], body: Data? = nil, timeout: TimeInterval = 15) {
        self.method = method
        self.url = url
        self.headers = headers
        self.body = body
        self.timeout = timeout
    }
}

public struct HTTPResponse: Sendable, Equatable {
    public var status: Int
    public var headers: [String: String]
    public var body: Data

    public init(status: Int, headers: [String: String] = [:], body: Data = Data()) {
        self.status = status
        self.headers = headers
        self.body = body
    }
}

/// An open response read line by line (`GET /v1/events`). Empty lines are kept:
/// they end server-sent events.
public struct HTTPLineStream: Sendable {
    public var status: Int
    public var headers: [String: String]
    /// The body of a non-2xx answer; empty for a stream that opened.
    public var errorBody: Data
    public var lines: AsyncThrowingStream<String, Error>

    public init(status: Int, headers: [String: String] = [:], errorBody: Data = Data(), lines: AsyncThrowingStream<String, Error>) {
        self.status = status
        self.headers = headers
        self.errorBody = errorBody
        self.lines = lines
    }
}

/// HTTPS to the call service. The app's implementation pins the server key
/// (URLSession); tests use fakes.
public protocol HTTPTransport: Sendable {
    func send(_ request: HTTPRequest) async throws -> HTTPResponse
    func openLines(_ request: HTTPRequest) async throws -> HTTPLineStream
}

/// Client for the device API. `token` supplies the current API token (it can change
/// after a rotation).
public final class LinkAPI: Sendable {
    public let baseURL: URL
    let transport: HTTPTransport
    let token: @Sendable () -> String?

    public init(baseURL: URL, transport: HTTPTransport, token: @escaping @Sendable () -> String?) {
        self.baseURL = baseURL
        self.transport = transport
        self.token = token
    }

    public func health() async throws -> HealthResponse { try await get("v1/health", auth: false) }
    /// `GET /v1/health` that gives up after `timeout` seconds without an answer.
    public func health(timeout: TimeInterval) async throws -> HealthResponse {
        let r = try await raw("GET", path: "v1/health", query: [], body: nil, auth: false, headers: [:], timeout: timeout)
        return try LinkJSON.decode(HealthResponse.self, from: r.body)
    }
    public func enroll(_ request: EnrollRequest) async throws -> EnrollResponse { try await send("POST", "v1/enroll", body: request, auth: false) }
    public func deviceSelf() async throws -> DeviceView { try await get("v1/devices/self") }
    public func revokeSelf() async throws { _ = try await raw("DELETE", path: "v1/devices/self", query: [], body: nil, auth: true, headers: [:]) }
    public func registerPush(_ registration: PushRegistration) async throws -> DeviceView { try await send("PUT", "v1/devices/self/push", body: registration) }
    public func rotate(_ request: RotateRequest) async throws -> RotateResponse { try await send("POST", "v1/devices/self/rotate", body: request) }
    public func activeCalls() async throws -> ActiveCallsResponse { try await get("v1/calls/active") }
    public func call(_ callId: String) async throws -> CallView { try await get("v1/calls/\(try segment(callId))") }
    /// Answers the ring `ring` (contract 4.2, "Rings"); nil sends `{}`, as before rings.
    public func answer(_ callId: String, ring: Int? = nil) async throws -> AnswerResponse {
        try await send("POST", "v1/calls/\(try segment(callId))/answer", body: RingRequest(ring: ring))
    }
    /// Declines the ring `ring` (contract 4.2, "Rings"); nil sends `{}`, as before rings.
    public func decline(_ callId: String, ring: Int? = nil) async throws -> DeclineResponse {
        try await send("POST", "v1/calls/\(try segment(callId))/decline", body: RingRequest(ring: ring))
    }
    public func hangup(_ callId: String) async throws -> HangupResponse { try await send("POST", "v1/calls/\(try segment(callId))/hangup", json: "{}") }
    /// A call's transcript (contract 4.14). `404 not_found` for a call without one (and from
    /// an older server).
    public func transcript(_ callId: String) async throws -> TranscriptResponse { try await get("v1/calls/\(try segment(callId))/transcript") }
    /// Corrects one segment of a ready transcript, or asks for a new summary. `200` is the
    /// transcript after it (`summary_pending` while the summary is made again); `409
    /// transcript_changed` when the segment isn't what this phone showed any more.
    public func editTranscript(_ callId: String, _ request: TranscriptEditRequest) async throws -> TranscriptResponse {
        try await send("PATCH", "v1/calls/\(try segment(callId))/transcript", body: request)
    }
    /// the owner's spellings for transcripts. An older server answers `404 not_found`.
    public func vocabulary() async throws -> Vocabulary { try await get("v1/vocabulary") }
    /// Replaces the whole list; `version` is the one it was made from (`409 vocabulary_changed`
    /// when it changed meanwhile, `422 invalid_field` for a term it refuses).
    public func putVocabulary(_ request: Vocabulary) async throws -> Vocabulary { try await send("PUT", "v1/vocabulary", body: request) }
    /// Sends a ringing call to the assistant instead of declining it (contract 4.16), with the
    /// contact's first name when there is one. `503 assistant_unavailable` without an OpenAI key.
    public func sendToAssistant(_ callId: String, _ request: AssistantRequest) async throws -> AssistantResponse {
        try await send("POST", "v1/calls/\(try segment(callId))/assistant", body: request)
    }
    /// Takes the call over from the assistant (contract 4.16): an `AnswerResponse` with `join`.
    public func pickup(_ callId: String) async throws -> AnswerResponse { try await send("POST", "v1/calls/\(try segment(callId))/pickup", json: "{}") }
    /// What is said with the assistant now (contract 4.16). `404` once the call ended, and from
    /// an older server.
    public func liveTranscript(_ callId: String) async throws -> LiveTranscript { try await get("v1/calls/\(try segment(callId))/live-transcript") }
    /// Records this call for a transcript, or not (contract 4.14). `409 transcribe_locked` for
    /// off on a connected call that is recorded; `404` from an older server.
    public func setTranscribe(_ callId: String, enabled: Bool) async throws -> TranscribeResponse {
        try await send("PUT", "v1/calls/\(try segment(callId))/transcribe", body: TranscribeRequest(enabled: enabled))
    }

    public func reportRing(_ callId: String, _ report: RingReport) async throws {
        _ = try await raw(
            "POST", path: "v1/calls/\(try segment(callId))/ring-report", query: [], body: try LinkJSON.encode(report), auth: true,
            headers: [:], timeout: 5
        )
    }

    /// The owning phone's media summary of a connected leg, once it is over (`204`; again `204` for
    /// a repeat). Best effort: one try, briefly; `404` for a call that is gone or not this phone's.
    public func reportQuality(_ callId: String, _ report: CallQualityReport) async throws {
        _ = try await raw(
            "POST", path: "v1/calls/\(try segment(callId))/quality", query: [], body: try LinkJSON.encode(report), auth: true,
            headers: [:], timeout: Self.qualityTimeout
        )
    }

    /// Seconds a quality report waits for its answer.
    public static let qualityTimeout: TimeInterval = 10

    /// `POST /v1/calls`. Retries of one tap reuse `idempotencyKey`; a new tap gets a new key.
    public func placeCall(to: String, idempotencyKey: String) async throws -> PlaceCallResponse {
        try await send("POST", "v1/calls", body: PlaceCallRequest(to: to), headers: ["Idempotency-Key": idempotencyKey])
    }

    public func history(limit: Int = 50, before: String? = nil) async throws -> HistoryResponse {
        var query = [URLQueryItem(name: "limit", value: String(limit))]
        if let before { query.append(URLQueryItem(name: "before", value: before)) }
        let r = try await raw("GET", path: "v1/history", query: query, body: nil, auth: true, headers: [:])
        return try LinkJSON.decode(HistoryResponse.self, from: r.body)
    }

    /// Calls whose transcript, summary or assistant message has `query`, newest first; the same
    /// answer and paging as `history` (`before` is the last page's `next_before`). `422
    /// invalid_field` for a query that isn't 1 to 120 characters; an older server answers `404`.
    public func searchHistory(_ request: HistorySearchRequest) async throws -> HistoryResponse {
        try await send("POST", "v1/history/search", body: request)
    }

    /// This month's OpenAI use and what needs a look (Settings › Link AI). An older server
    /// answers `404 not_found`.
    public func aiStatus() async throws -> AIStatus { try await get("v1/ai/status") }

    /// Deletes calls from the shared history, on every phone (`204`). Unknown ids are
    /// ignored; a server from before deleting answers `404 not_found`.
    public func deleteHistory(_ request: HistoryDeleteRequest) async throws {
        _ = try await raw("POST", path: "v1/history/delete", query: [], body: try LinkJSON.encode(request), auth: true, headers: [:])
    }

    // MARK: SMS (contract 4.7)

    /// Deletes texts, or a whole conversation, from the shared inbox on every phone (`204`).
    public func deleteSMS(_ request: SMSDeleteRequest) async throws {
        _ = try await raw("POST", path: "v1/sms/delete", query: [], body: try LinkJSON.encode(request), auth: true, headers: [:])
    }

    /// The requests that wait for the Pixel (send, retry, reconcile, sync) get 90 s, well
    /// past the server's own wait for the Pixel: a slow send that worked isn't shown as
    /// "not sure".
    public static let smsPixelTimeout: TimeInterval = 90

    public func smsMessages(limit: Int = 50, before: String? = nil) async throws -> SMSMessagesResponse {
        var query = [URLQueryItem(name: "limit", value: String(limit))]
        if let before { query.append(URLQueryItem(name: "before", value: before)) }
        let r = try await raw("GET", path: "v1/sms/messages", query: query, body: nil, auth: true, headers: [:])
        return try LinkJSON.decode(SMSMessagesResponse.self, from: r.body)
    }

    public func smsMessage(_ messageId: String) async throws -> SMSMessage {
        let r: SMSMessageResponse = try await get("v1/sms/messages/\(try segment(messageId))")
        return r.message
    }

    /// `POST /v1/sms/messages`. Every try of one send reuses `idempotencyKey`, so the server
    /// sends it at most once; a new tap on Send gets a new key.
    public func sendSMS(_ request: SendSMSRequest, idempotencyKey: String) async throws -> SMSMessage {
        let r = try await raw(
            "POST", path: "v1/sms/messages", query: [], body: try LinkJSON.encode(request), auth: true,
            headers: ["Idempotency-Key": idempotencyKey], timeout: Self.smsPixelTimeout
        )
        return try LinkJSON.decode(SMSMessageResponse.self, from: r.body).message
    }

    public func checkSMS(_ key: String) async throws -> SMSMessage {
        let r = try await raw(
            "POST", path: "v1/sms/check", query: [], body: try LinkJSON.encode(SMSCheckRequest(idempotencyKey: key)),
            auth: true, headers: [:], timeout: Self.smsPixelTimeout
        )
        return try LinkJSON.decode(SMSMessageResponse.self, from: r.body).message
    }

    /// Asks the server what the Pixel reported for an uncertain send; never sends.
    public func reconcileSMS(_ messageId: String) async throws -> SMSMessage {
        let r = try await raw(
            "POST", path: "v1/sms/messages/\(try segment(messageId))/reconcile", query: [], body: Data("{}".utf8), auth: true,
            headers: [:], timeout: Self.smsPixelTimeout
        )
        return try LinkJSON.decode(SMSMessageResponse.self, from: r.body).message
    }

    /// Sends a failed message again (an uncertain one is reconciled first by the server).
    public func retrySMS(_ messageId: String) async throws -> SMSMessage {
        let r = try await raw(
            "POST", path: "v1/sms/messages/\(try segment(messageId))/retry", query: [], body: Data("{}".utf8), auth: true,
            headers: [:], timeout: Self.smsPixelTimeout
        )
        return try LinkJSON.decode(SMSMessageResponse.self, from: r.body).message
    }

    /// Asks the server to take in what the Pixel reported now (pull to refresh).
    public func syncSMS() async throws -> SMSSyncResponse {
        let r = try await raw("POST", path: "v1/sms/sync", query: [], body: Data("{}".utf8), auth: true, headers: [:], timeout: Self.smsPixelTimeout)
        return try LinkJSON.decode(SMSSyncResponse.self, from: r.body)
    }

    // MARK: Favourites (contract 4.8)

    /// The shared list of favourite numbers and its version.
    public func favourites() async throws -> FavouritesResponse { try await get("v1/favourites") }

    /// `GET /v1/status` (contract 4.11) and the answer's `Date` (Link's clock), nil without a
    /// readable one. An older server answers 404 `not_found`.
    public func status() async throws -> (status: StatusResponse, date: Date?) {
        let r = try await raw("GET", path: "v1/status", query: [], body: nil, auth: true, headers: [:])
        let date = r.headers.first { $0.key.lowercased() == "date" }.flatMap { HTTPDate.parse($0.value) }
        return (try LinkJSON.decode(StatusResponse.self, from: r.body), date)
    }

    // MARK: This Pixel (contract 4.10)

    /// `GET /v1/gateway` and the answer's `Date` (Link's clock), nil without a readable one.
    /// An older server answers 404 `not_found`.
    public func gateway() async throws -> (status: GatewayStatus, date: Date?) {
        try Self.gatewayAnswer(try await raw("GET", path: "v1/gateway", query: [], body: nil, auth: true, headers: [:]))
    }

    /// `PATCH /v1/gateway` with only `management`: the revision the change was made from and
    /// what changed. `200` is the new status; choices changed meanwhile answer `409
    /// settings_changed`, a Pixel no longer paired `409 gateway_not_paired`.
    public func patchGatewayManagement(_ request: GatewayManagementRequest) async throws -> (status: GatewayStatus, date: Date?) {
        try Self.gatewayAnswer(try await raw("PATCH", path: "v1/gateway", query: [], body: try LinkJSON.encode(request), auth: true, headers: [:]))
    }

    static func gatewayAnswer(_ r: HTTPResponse) throws -> (status: GatewayStatus, date: Date?) {
        let date = r.headers.first { $0.key.lowercased() == "date" }.flatMap { HTTPDate.parse($0.value) }
        return (try LinkJSON.decode(GatewayStatus.self, from: r.body), date)
    }

    // MARK: Phones (contract 4.13)

    /// Every enrolled phone. An older server answers 404 `not_found`.
    public func devices() async throws -> DevicesResponse { try await get("v1/devices") }

    /// Renames, disables or enables a phone; the answer is the phone after the change. The
    /// phone asking can't disable itself (`409 device_self`).
    public func updateDevice(_ deviceId: String, _ request: DeviceUpdateRequest) async throws -> PhoneView {
        try await send("PATCH", "v1/devices/\(try segment(deviceId))", body: request)
    }

    /// Removes a phone (`204`; again `204` when it was removed already). The phone asking
    /// can't remove itself (`409 device_self`).
    public func revokeDevice(_ deviceId: String) async throws {
        _ = try await raw("POST", path: "v1/devices/\(try segment(deviceId))/revoke", query: [], body: nil, auth: true, headers: [:])
    }

    /// A one-time code to add a phone (`201`): home Wi-Fi only (`403 home_lan_only`); with the
    /// answer's `Date` (Link's clock), nil without a readable one.
    public func createEnrollmentCode(_ request: EnrollmentCodeRequest) async throws -> (code: EnrollmentCodeResponse, date: Date?) {
        let r = try await raw("POST", path: "v1/enrollment-codes", query: [], body: try LinkJSON.encode(request), auth: true, headers: [:])
        let date = r.headers.first { $0.key.lowercased() == "date" }.flatMap { HTTPDate.parse($0.value) }
        return (try LinkJSON.decode(EnrollmentCodeResponse.self, from: r.body), date)
    }

    // MARK: Joining with a PIN (home LAN only)

    /// `GET /v1/pairing` without the token: whether Link takes a first PIN (`setup`), a PIN
    /// (`join`) or neither (`locked`). An older Link answers `404`, away from home `403
    /// home_lan_only`.
    public func pairing(timeout: TimeInterval = 15) async throws -> PairingStatus {
        let r = try await raw("GET", path: "v1/pairing", query: [], body: nil, auth: false, headers: [:], timeout: timeout)
        return try LinkJSON.decode(PairingStatus.self, from: r.body)
    }

    /// `POST /v1/pairing` without the token: sets up the first PIN or joins with it (`201`, the
    /// enrollment's answer). `403 forbidden` for a wrong PIN or a mode that changed meanwhile.
    public func pair(_ request: PairingRequest) async throws -> EnrollResponse { try await send("POST", "v1/pairing", body: request, auth: false) }

    /// `PUT /v1/pairing`: sets the PIN, or changes it with `current_pin` (`204`).
    public func setPairingPin(_ request: PairingPinRequest) async throws {
        _ = try await raw("PUT", path: "v1/pairing", query: [], body: try LinkJSON.encode(request), auth: true, headers: [:])
    }

    // MARK: Settings (docs/server-settings.md A)

    /// `GET /v1/settings` and the answer's `Date` (Link's clock), nil without a readable one.
    /// An older server answers 404 `not_found`.
    public func settings() async throws -> (settings: SettingsResponse, date: Date?) {
        try Self.settingsAnswer(try await raw("GET", path: "v1/settings", query: [], body: nil, auth: true, headers: [:]))
    }

    /// `PATCH /v1/settings` with the fields changed and the version they were changed from.
    /// `200` is the new document; a document changed meanwhile answers `409 settings_changed`,
    /// a field it refuses `422 invalid_field`.
    public func patchSettings(_ request: SettingsPatchRequest) async throws -> (settings: SettingsResponse, date: Date?) {
        try Self.settingsAnswer(try await raw("PATCH", path: "v1/settings", query: [], body: try LinkJSON.encode(request), auth: true, headers: [:]))
    }

    static func settingsAnswer(_ r: HTTPResponse) throws -> (settings: SettingsResponse, date: Date?) {
        let date = r.headers.first { $0.key.lowercased() == "date" }.flatMap { HTTPDate.parse($0.value) }
        return (try LinkJSON.decode(SettingsResponse.self, from: r.body), date)
    }

    /// Replaces the whole list. `version` is the one the change was made from: a list
    /// changed meanwhile answers `409 favourites_changed`, a number it refuses `422`.
    public func putFavourites(_ request: FavouritesPutRequest) async throws -> FavouritesResponse {
        try await send("PUT", "v1/favourites", body: request)
    }

    /// `GET /v1/events` as decoded items. The stream ends by throwing (closed, timed
    /// out, refused); the caller reconnects with backoff, and `hello` resynchronises.
    public func events() -> AsyncThrowingStream<StreamItem, Error> {
        AsyncThrowingStream { continuation in
            let task = Task {
                do {
                    var request = try self.request("GET", path: "v1/events", query: [], body: nil, auth: true, headers: ["Accept": "text/event-stream"])
                    request.timeout = 45 // a ping comes every 15 s
                    let stream = try await self.transport.openLines(request)
                    guard (200..<300).contains(stream.status) else {
                        throw APIError.from(status: stream.status, headers: stream.headers, body: stream.errorBody)
                    }
                    continuation.yield(.connected)
                    var parser = SSEParser()
                    for try await line in stream.lines {
                        guard let event = parser.feed(line) else { continue }
                        if let decoded = LinkEvent.decode(event) {
                            continuation.yield(.event(decoded))
                        } else if let whatsapp = WhatsAppEvent.decode(event) {
                            continuation.yield(.whatsapp(whatsapp))
                        }
                    }
                    throw TransportError.unreachable("event stream closed")
                } catch {
                    continuation.finish(throwing: error)
                }
            }
            continuation.onTermination = { _ in task.cancel() }
        }
    }

    // MARK: - plumbing

    static let callIdPattern = try! NSRegularExpression(pattern: "^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")

    func segment(_ id: String) throws -> String {
        guard Self.callIdPattern.firstMatch(in: id, range: NSRange(id.startIndex..., in: id)) != nil else {
            throw APIError(httpStatus: 0, code: "invalid_call_id")
        }
        return id
    }

    func get<T: Decodable>(_ path: String, auth: Bool = true) async throws -> T {
        let r = try await raw("GET", path: path, query: [], body: nil, auth: auth, headers: [:])
        return try LinkJSON.decode(T.self, from: r.body)
    }

    func send<T: Decodable, B: Encodable>(_ method: String, _ path: String, body: B, auth: Bool = true, headers: [String: String] = [:]) async throws -> T {
        let data = try LinkJSON.encode(body)
        let r = try await raw(method, path: path, query: [], body: data, auth: auth, headers: headers)
        return try LinkJSON.decode(T.self, from: r.body)
    }

    func send<T: Decodable>(_ method: String, _ path: String, json: String) async throws -> T {
        let r = try await raw(method, path: path, query: [], body: Data(json.utf8), auth: true, headers: [:])
        return try LinkJSON.decode(T.self, from: r.body)
    }

    func raw(_ method: String, path: String, query: [URLQueryItem], body: Data?, auth: Bool, headers: [String: String], timeout: TimeInterval? = nil) async throws -> HTTPResponse {
        var request = try request(method, path: path, query: query, body: body, auth: auth, headers: headers)
        if let timeout { request.timeout = timeout }
        let response = try await transport.send(request)
        guard (200..<300).contains(response.status) else {
            throw APIError.from(status: response.status, headers: response.headers, body: response.body)
        }
        return response
    }

    func request(_ method: String, path: String, query: [URLQueryItem], body: Data?, auth: Bool, headers: [String: String]) throws -> HTTPRequest {
        var comps = URLComponents(url: baseURL.appendingPathComponent(path), resolvingAgainstBaseURL: false)!
        if !query.isEmpty { comps.queryItems = query }
        var all = headers
        if body != nil { all["Content-Type"] = "application/json" }
        if auth {
            guard let t = token() else { throw APIError(httpStatus: 401, code: "unauthorized") }
            all["Authorization"] = "Bearer \(t)"
        }
        return HTTPRequest(method: method, url: comps.url!, headers: all, body: body)
    }
}

/// An HTTP `Date` header (RFC 9110 IMF-fixdate: `Wed, 18 May 2033 03:33:20 GMT`).
public enum HTTPDate {
    public static func parse(_ text: String) -> Date? {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.timeZone = TimeZone(identifier: "GMT")
        f.dateFormat = "EEE, dd MMM yyyy HH:mm:ss 'GMT'"
        return f.date(from: text.trimmingCharacters(in: .whitespaces))
    }
}

// MARK: - Event stream

/// One server-sent event (contract section 6).
public struct SSEEvent: Sendable, Equatable {
    public var id: String?
    public var event: String
    public var data: String
}

/// Line parser for text/event-stream: `id:`, `event:` and `data:` fields, `:`
/// comments (the 15 s pings), and a blank line ending each event.
public struct SSEParser: Sendable {
    private var id: String?
    private var event: String?
    private var data: String?

    public init() {}

    /// Feeds one line (without its line ending); returns an event when `line` completes one.
    public mutating func feed(_ line: String) -> SSEEvent? {
        if line.isEmpty {
            defer { id = nil; event = nil; data = nil }
            guard data != nil || event != nil else { return nil }
            return SSEEvent(id: id, event: event ?? "message", data: data ?? "")
        }
        if line.hasPrefix(":") { return nil }
        let field: Substring
        var value: Substring
        if let colon = line.firstIndex(of: ":") {
            field = line[..<colon]
            value = line[line.index(after: colon)...]
            if value.hasPrefix(" ") { value = value.dropFirst() }
        } else {
            field = Substring(line)
            value = ""
        }
        switch field {
        case "id": id = String(value)
        case "event": event = String(value)
        case "data": data = data.map { $0 + "\n" + value } ?? String(value)
        default: break
        }
        return nil
    }
}

/// Splits a byte stream into lines on `\n`, dropping a trailing `\r`, and keeps empty
/// lines (URLSession's `AsyncBytes.lines` drops them, and SSE needs them).
public struct LineSplitter: Sendable {
    private var buffer: [UInt8] = []

    public init() {}

    public mutating func feed(_ byte: UInt8) -> String? {
        if byte == UInt8(ascii: "\n") {
            if buffer.last == UInt8(ascii: "\r") { buffer.removeLast() }
            defer { buffer.removeAll(keepingCapacity: true) }
            return String(decoding: buffer, as: UTF8.self)
        }
        buffer.append(byte)
        return nil
    }

    /// A chunk as the network hands it over: the lines it completes, as `feed` would give
    /// them byte by byte. A line within the chunk is made from it directly; only a part
    /// line at a chunk's edge is kept in the buffer.
    public mutating func feed(_ chunk: Data) -> [String] {
        var lines: [String] = []
        chunk.withUnsafeBytes { (raw: UnsafeRawBufferPointer) in
            let bytes = raw.bindMemory(to: UInt8.self)
            var start = 0
            while let newline = bytes[start...].firstIndex(of: UInt8(ascii: "\n")) {
                if buffer.isEmpty {
                    var end = newline
                    if end > start, bytes[end - 1] == UInt8(ascii: "\r") { end -= 1 }
                    lines.append(String(decoding: UnsafeBufferPointer(rebasing: bytes[start..<end]), as: UTF8.self))
                } else {
                    buffer.append(contentsOf: bytes[start..<newline])
                    if buffer.last == UInt8(ascii: "\r") { buffer.removeLast() }
                    lines.append(String(decoding: buffer, as: UTF8.self))
                    buffer.removeAll(keepingCapacity: true)
                }
                start = newline + 1
            }
            buffer.append(contentsOf: bytes[start...])
        }
        return lines
    }
}

/// Decoded events Link acts on.
public enum LinkEvent: Sendable, Equatable {
    case hello(HelloEvent)
    case call(CallView)
    case device(DeviceView)
    /// A message arrived, was sent, or changed status (on every phone).
    case sms(SMSMessage)
    /// The favourites changed (on any phone): read them again.
    case favourites(FavouritesEvent)
    /// Calls or texts were deleted (on any phone): drop them at once.
    case deleted(DeletedEvent)
    /// The settings changed (on any phone): read them again.
    case settings(SettingsEvent)
    /// A call's transcript changed state: move its mark, reload it while it's open.
    case transcript(TranscriptEvent)
    /// New or changed segments of the live transcript of a call the assistant has.
    case liveTranscript(LiveTranscriptEvent)

    public static func decode(_ e: SSEEvent) -> LinkEvent? {
        let data = Data(e.data.utf8)
        switch e.event {
        case "hello": return (try? LinkJSON.decode(HelloEvent.self, from: data)).map(LinkEvent.hello)
        case "call": return (try? LinkJSON.decode(CallView.self, from: data)).map(LinkEvent.call)
        case "device": return (try? LinkJSON.decode(DeviceView.self, from: data)).map(LinkEvent.device)
        case "sms": return (try? LinkJSON.decode(SMSMessage.self, from: data)).map(LinkEvent.sms)
        case "favourites": return (try? LinkJSON.decode(FavouritesEvent.self, from: data)).map(LinkEvent.favourites)
        case "deleted": return (try? LinkJSON.decode(DeletedEvent.self, from: data)).map(LinkEvent.deleted)
        case "settings": return (try? LinkJSON.decode(SettingsEvent.self, from: data)).map(LinkEvent.settings)
        case "transcript": return (try? LinkJSON.decode(TranscriptEvent.self, from: data)).map(LinkEvent.transcript)
        case "live_transcript": return (try? LinkJSON.decode(LiveTranscriptEvent.self, from: data)).map(LinkEvent.liveTranscript)
        // Events this build doesn't know (a newer server) are skipped.
        default: return nil
        }
    }
}

public enum StreamItem: Sendable, Equatable {
    case connected
    case event(LinkEvent)
    /// The `whatsapp` event (contract 4.20), apart from `LinkEvent` so no call path sees it:
    /// only ids, a status or someone typing; the app reads what changed itself.
    case whatsapp(WhatsAppEvent)
}
