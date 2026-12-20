import CryptoKit
import LinkKit
import Security
import XCTest
@testable import Link

final class PinTests: XCTestCase {
    /// An ECDSA P-256 self-signed certificate like the call service's (openssl, CN
    /// "link-callsvc test", SAN 127.0.0.1). Public data only; its key was thrown away.
    static let certificate = Data(base64Encoded: """
    MIIBrDCCAVGgAwIBAgIUEFLMde1B0SOyYW/nYpW39vcgec4wCgYIKoZIzj0EAwIwHDEaMBgGA1UEAwwRbGluay1jYWxsc3ZjIHRlc3QwIBcNMjYxMjExMDExMTE0WhgPMjEyNjExMTcwMTExMTRaMBwxGjAYBgNVBAMMEWxpbmstY2FsbHN2YyB0ZXN0MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAERuBQLAdA5KJbKSz+2h8oeJa6hJL2dULEk4VWRPwX9sS42XN9hUHX8RMoqaQtSrZe/T7XxbPJEmYnZjFUuQO+QqNvMG0wHQYDVR0OBBYEFHIPdKTURtkBnTP46yiR3HQTrLi6MB8GA1UdIwQYMBaAFHIPdKTURtkBnTP46yiR3HQTrLi6MA8GA1UdEwEB/wQFMAMBAf8wGgYDVR0RBBMwEYcEfwAAAYIJbG9jYWxob3N0MAoGCCqGSM49BAMCA0kAMEYCIQC26bq7hopA3wuwfihmQfZkufBdyl74+57yB6q4ByIxpgIhAI1rYjlb1sio6f5MsbknupNJ3ZMCbvIDpuUEZbRZdxaF
    """, options: .ignoreUnknownCharacters)!

    /// Its pin, computed outside the app twice: `openssl x509 -pubkey | openssl pkey -pubin
    /// -outform DER | openssl dgst -sha256 -binary | base64url`, and Go's
    /// `base64.RawURLEncoding(sha256.Sum256(cert.RawSubjectPublicKeyInfo))` (= `tlsutil.SPKIPin`).
    static let pin = "GeXl6i78zfkNzywxZDZ8T3_qotNlyl899kr_PsWEgdM"

    func testPinOfKnownCertificate() {
        XCTAssertEqual(SPKIPin.of(certificateDER: Self.certificate), Self.pin)
        XCTAssertTrue(Pins.isWellFormed(Self.pin))
    }

    /// The same pin from iOS's own view of the key: the raw point from Security, behind
    /// the fixed P-256 SubjectPublicKeyInfo header.
    func testPinMatchesSecurityFrameworkKey() throws {
        let cert = try XCTUnwrap(SecCertificateCreateWithData(nil, Self.certificate as CFData))
        let key = try XCTUnwrap(SecCertificateCopyKey(cert))
        let point = try XCTUnwrap(SecKeyCopyExternalRepresentation(key, nil) as Data?)
        let spki = DERBuild.hex("3059301306072a8648ce3d020106082a8648ce3d030107034200") + point
        XCTAssertEqual(Pins.base64url(Data(SHA256.hash(data: spki))), Self.pin)
    }

    func testNotACertificate() {
        XCTAssertNil(SPKIPin.of(certificateDER: Data("not a certificate".utf8)))
        XCTAssertNil(SPKIPin.of(certificateDER: Data()))
    }
}

/// The pinned transport against a real TLS server on 127.0.0.1 with a certificate made
/// at run time.
final class PinnedTransportTests: XCTestCase {
    private var identity: TestIdentity!
    private var server: TestTLSServer?

    override func setUpWithError() throws {
        identity = try TestIdentity.make()
    }

    override func tearDown() {
        server?.stop()
        identity?.remove()
    }

    private var expectedPin: String { Pins.base64url(Data(SHA256.hash(data: identity.spki))) }

    private func serve(_ response: String, then pieces: [String] = []) async throws -> URL {
        let s = try TestTLSServer(identity: identity.identity, response: response, then: pieces)
        server = s
        let port = try await s.start()
        return URL(string: "https://127.0.0.1:\(port)/")!
    }

    func testTheTestCertificateHasTheExpectedPin() {
        XCTAssertEqual(SPKIPin.of(certificateDER: identity.certificateDER), expectedPin)
    }

    func testSendsWithTheRightPin() async throws {
        let body = #"{"status":"ok"}"#
        let base = try await serve("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: \(body.utf8.count)\r\nConnection: close\r\n\r\n\(body)")
        let transport = PinnedTransport(pin: expectedPin)
        let r = try await transport.send(HTTPRequest(method: "POST", url: base.appendingPathComponent("v1/devices/self/push"), headers: ["Authorization": "Bearer lnkd_test"], body: Data("{}".utf8)))
        XCTAssertEqual(r.status, 200)
        XCTAssertEqual(String(decoding: r.body, as: UTF8.self), body)
        XCTAssertEqual(r.headers.first { $0.key.lowercased() == "content-type" }?.value, "application/json")
        let head = try XCTUnwrap(server?.requests.first)
        XCTAssertTrue(head.hasPrefix("POST /v1/devices/self/push HTTP/1.1"), head)
        XCTAssertTrue(head.contains("Authorization: Bearer lnkd_test"))
    }

    func testOtherKeyIsPinMismatchAndNothingIsSent() async throws {
        let base = try await serve("HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
        let transport = PinnedTransport(pin: PinTests.pin) // another server's pin
        do {
            _ = try await transport.send(HTTPRequest(method: "GET", url: base.appendingPathComponent("v1/devices/self")))
            XCTFail("a server with another key was trusted")
        } catch {
            XCTAssertEqual(error as? TransportError, .pinMismatch)
            XCTAssertTrue(error.isPinMismatch)
        }
        XCTAssertEqual(server?.requests.count, 0)
    }

    func testAPIErrorFromAnswerIsNotATransportError() async throws {
        let body = #"{"error":{"code":"unauthorized","message":"x"}}"#
        let base = try await serve("HTTP/1.1 401 Unauthorized\r\nContent-Type: application/json\r\nContent-Length: \(body.utf8.count)\r\nConnection: close\r\n\r\n\(body)")
        let api = URLSessionConnector().api(base: base, pin: expectedPin) { "lnkd_test" }
        do {
            _ = try await api.deviceSelf()
            XCTFail("expected 401")
        } catch {
            XCTAssertEqual(error as? APIError, APIError(httpStatus: 401, code: "unauthorized"))
        }
    }

    func testProbeReadsThePinWithoutSendingARequest() async throws {
        let base = try await serve("HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
        let pin = try await URLSessionConnector().probePin(base: base)
        XCTAssertEqual(pin, expectedPin)
        try await Task.sleep(nanoseconds: 200_000_000)
        XCTAssertEqual(server?.requests.count, 0, "the probe must not send anything")
    }

    func testDiscoveryReadsModeOverPinnedTLSWithoutCredentials() async throws {
        let body = #"{"mode":"join"}"#
        let base = try await serve("HTTP/1.1 200 OK\r\nContent-Length: \(body.utf8.count)\r\nConnection: close\r\n\r\n\(body)")
        let api = URLSessionConnector().api(base: base, pin: expectedPin) { "unused" }
        let status = try await api.pairing(timeout: 4)
        XCTAssertEqual(status.modeValue, .join)
        let request = try XCTUnwrap(server?.requests.first)
        XCTAssertTrue(request.hasPrefix("GET /v1/pairing HTTP/1.1"))
        XCTAssertFalse(request.lowercased().contains("authorization:"))
    }

    func testDiscoveryLimitsAnUntrustedReply() async throws {
        let body = String(repeating: "x", count: 4097)
        let base = try await serve("HTTP/1.1 200 OK\r\nContent-Length: \(body.utf8.count)\r\nConnection: close\r\n\r\n\(body)")
        let transport = PinnedTransport(pin: expectedPin)
        do {
            _ = try await transport.send(HTTPRequest(method: "GET", url: base.appendingPathComponent("v1/pairing")))
            XCTFail("oversize status accepted")
        } catch {
            XCTAssertEqual(error as? TransportError, .unreachable("oversize pairing status"))
        }
    }

    func testEventStreamKeepsEmptyLines() async throws {
        let sse = "id: 1\nevent: hello\ndata: {\"active_calls\":[]}\n\n: ping\n\r\n"
        let base = try await serve("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n\(sse)")
        let transport = PinnedTransport(pin: expectedPin)
        let stream = try await transport.openLines(HTTPRequest(method: "GET", url: base.appendingPathComponent("v1/events"), headers: ["Accept": "text/event-stream"], timeout: 10))
        XCTAssertEqual(stream.status, 200)
        var lines: [String] = []
        for try await line in stream.lines { lines.append(line) }
        XCTAssertEqual(lines, ["id: 1", "event: hello", #"data: {"active_calls":[]}"#, "", ": ping", ""])
    }

    /// The stream's bytes arrive in pieces (a line cut in two, `\r\n` across a pause): the
    /// lines come out whole and in order.
    func testEventStreamJoinsLinesAcrossChunks() async throws {
        let head = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n"
        let base = try await serve(head + "id: 1\nevent: hel", then: ["lo\r", "\ndata: {}\n\n", ": ping\n"])
        let transport = PinnedTransport(pin: expectedPin)
        let stream = try await transport.openLines(HTTPRequest(method: "GET", url: base.appendingPathComponent("v1/events"), headers: ["Accept": "text/event-stream"], timeout: 10))
        XCTAssertEqual(stream.status, 200)
        var lines: [String] = []
        for try await line in stream.lines { lines.append(line) }
        XCTAssertEqual(lines, ["id: 1", "event: hello", "data: {}", "", ": ping"])
    }

    func testEventStreamWithAnotherKeyIsPinMismatch() async throws {
        let base = try await serve("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n: ping\n")
        let transport = PinnedTransport(pin: PinTests.pin)
        do {
            _ = try await transport.openLines(HTTPRequest(method: "GET", url: base.appendingPathComponent("v1/events")))
            XCTFail("a server with another key was trusted")
        } catch {
            XCTAssertEqual(error as? TransportError, .pinMismatch)
        }
        XCTAssertEqual(server?.requests.count, 0)
    }

    func testEventStreamRefusedCarriesTheErrorBody() async throws {
        let body = #"{"error":{"code":"device_disabled","message":"x"}}"#
        let base = try await serve("HTTP/1.1 403 Forbidden\r\nContent-Type: application/json\r\nContent-Length: \(body.utf8.count)\r\nConnection: close\r\n\r\n\(body)")
        let transport = PinnedTransport(pin: expectedPin)
        let stream = try await transport.openLines(HTTPRequest(method: "GET", url: base.appendingPathComponent("v1/events")))
        XCTAssertEqual(stream.status, 403)
        XCTAssertEqual(APIError.from(status: stream.status, headers: stream.headers, body: stream.errorBody).code, "device_disabled")
    }

    func testNothingListeningIsUnreachable() async throws {
        let transport = PinnedTransport(pin: expectedPin)
        do {
            _ = try await transport.send(HTTPRequest(method: "GET", url: URL(string: "https://127.0.0.1:1/v1/health")!, timeout: 5))
            XCTFail("expected a failure")
        } catch {
            guard case .unreachable = error as? TransportError else { return XCTFail("got \(error)") }
            XCTAssertTrue(error.isNetworkFailure)
        }
        do {
            _ = try await URLSessionConnector().probePin(base: URL(string: "https://127.0.0.1:1/")!)
            XCTFail("expected a failure")
        } catch {
            guard case .unreachable = error as? TransportError else { return XCTFail("got \(error)") }
        }
    }
}
