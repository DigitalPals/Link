import CryptoKit
import Foundation
import LinkKit
import Security

/// The server key's pin as `tlsutil.SPKIPin` computes it: base64url (no padding) of the
/// SHA-256 of the leaf certificate's DER SubjectPublicKeyInfo.
enum SPKIPin {
    static func of(certificateDER der: Data) -> String? {
        guard let spki = Pins.subjectPublicKeyInfo(certificateDER: [UInt8](der)) else { return nil }
        return Pins.base64url(Data(SHA256.hash(data: spki)))
    }

    /// The pin of the leaf certificate a server presented.
    static func of(_ trust: SecTrust) -> String? {
        guard let chain = SecTrustCopyCertificateChain(trust) as? [SecCertificate], let leaf = chain.first else { return nil }
        return of(certificateDER: SecCertificateCopyData(leaf) as Data)
    }
}

/// Handles the TLS server-trust challenge of one request. The call service's certificate
/// is self-signed and its name is an IP or a Tailscale name, so the system's trust
/// evaluation is replaced entirely: the only thing trusted is the enrolled key.
final class PinCheck: NSObject, URLSessionTaskDelegate, @unchecked Sendable {
    enum Mode: Sendable {
        /// Continue only when the server's key has this pin.
        case require(String)
        /// Read the server's pin and stop before anything is sent.
        case probe
    }

    let mode: Mode
    private let lock = NSLock()
    private var _presented: String?
    private var _mismatch = false

    init(_ mode: Mode) { self.mode = mode }

    // Pairing PINs and credentials belong only at the verified HTTPS endpoint.
    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest) async -> URLRequest? {
        nil
    }

    /// The pin the server presented, once the handshake got that far.
    var presented: String? { lock.withLock { _presented } }
    /// The server presented another key (or none that could be read).
    var mismatch: Bool { lock.withLock { _mismatch } }

    func urlSession(_ session: URLSession, task: URLSessionTask, didReceive challenge: URLAuthenticationChallenge) async -> (URLSession.AuthChallengeDisposition, URLCredential?) {
        guard challenge.protectionSpace.authenticationMethod == NSURLAuthenticationMethodServerTrust,
              let trust = challenge.protectionSpace.serverTrust
        else { return (.performDefaultHandling, nil) }
        let pin = SPKIPin.of(trust)
        lock.withLock { _presented = pin }
        switch mode {
        case .probe:
            return (.cancelAuthenticationChallenge, nil)
        case .require(let wanted):
            if let pin, pin == wanted { return (.useCredential, URLCredential(trust: trust)) }
            lock.withLock { _mismatch = true }
            Log.net.error("server key doesn't match the enrolled pin")
            return (.cancelAuthenticationChallenge, nil)
        }
    }
}

/// HTTPS to the call service over URLSession, trusting only the enrolled pin.
final class PinnedTransport: HTTPTransport {
    let pin: String
    private let session: URLSession

    init(pin: String) {
        self.pin = pin
        session = URLSession(configuration: Self.configuration())
    }

    deinit { session.finishTasksAndInvalidate() }

    static func configuration() -> URLSessionConfiguration {
        let c = URLSessionConfiguration.ephemeral
        c.urlCache = nil
        c.requestCachePolicy = .reloadIgnoringLocalCacheData
        c.httpCookieStorage = nil
        c.httpShouldSetCookies = false
        c.waitsForConnectivity = false
        c.tlsMinimumSupportedProtocolVersion = .TLSv12
        // The event stream stays open for a whole call; each request sets its own idle timeout.
        c.timeoutIntervalForResource = 24 * 60 * 60
        return c
    }

    static func urlRequest(_ r: HTTPRequest) -> URLRequest {
        var u = URLRequest(url: r.url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: r.timeout)
        u.httpMethod = r.method
        u.httpBody = r.body
        for (name, value) in r.headers { u.setValue(value, forHTTPHeaderField: name) }
        return u
    }

    func send(_ request: HTTPRequest) async throws -> HTTPResponse {
        let check = PinCheck(.require(pin))
        do {
            // Discovery can reach a server advertised by anyone on the LAN.
            // Limit the untrusted status reply before buffering or decoding it.
            if request.method == "GET", request.url.path == "/v1/pairing" {
                let (bytes, response) = try await session.bytes(for: Self.urlRequest(request), delegate: check)
                defer { bytes.task.cancel() }
                let http = try Self.http(response)
                var data = Data()
                for try await byte in bytes {
                    guard data.count < 4096 else { throw TransportError.unreachable("oversize pairing status") }
                    data.append(byte)
                }
                return HTTPResponse(status: http.statusCode, headers: Self.headers(http), body: data)
            }
            let (data, response) = try await session.data(for: Self.urlRequest(request), delegate: check)
            let http = try Self.http(response)
            return HTTPResponse(status: http.statusCode, headers: Self.headers(http), body: data)
        } catch {
            throw Self.map(error, check)
        }
    }

    /// The event stream: a data task whose delegate gets the body in the chunks URLSession
    /// hands over and splits them into lines there (no async step per byte). It shares the
    /// session (and so the connection) with the other requests.
    func openLines(_ request: HTTPRequest) async throws -> HTTPLineStream {
        let check = PinCheck(.require(pin))
        let (chunks, feed) = AsyncThrowingStream<Data, Error>.makeStream()
        let stream = LineStreamDelegate(check: check, chunks: feed)
        let task = session.dataTask(with: Self.urlRequest(request))
        task.delegate = stream
        feed.onTermination = { _ in task.cancel() }
        let http: HTTPURLResponse
        do {
            task.resume()
            let response = try await withTaskCancellationHandler {
                try await stream.response()
            } onCancel: {
                task.cancel()
            }
            http = try Self.http(response)
        } catch {
            task.cancel()
            throw Self.map(error, check)
        }
        let headers = Self.headers(http)
        guard (200..<300).contains(http.statusCode) else {
            // An error body is small JSON (contract section 7); read up to 64 KiB of it.
            var body = Data()
            do {
                for try await chunk in chunks {
                    body.append(chunk)
                    if body.count >= 65_536 { break }
                }
            } catch {}
            task.cancel()
            return HTTPLineStream(status: http.statusCode, headers: headers, errorBody: Data(body.prefix(65_536)), lines: AsyncThrowingStream { $0.finish() })
        }
        let lines = AsyncThrowingStream<String, Error> { continuation in
            let reader = Task {
                var splitter = LineSplitter()
                do {
                    for try await chunk in chunks {
                        for line in splitter.feed(chunk) { continuation.yield(line) }
                    }
                    continuation.finish()
                } catch {
                    continuation.finish(throwing: Self.map(error, check))
                }
            }
            continuation.onTermination = { _ in
                reader.cancel()
                task.cancel()
            }
        }
        return HTTPLineStream(status: http.statusCode, headers: headers, lines: lines)
    }

    static func http(_ response: URLResponse) throws -> HTTPURLResponse {
        guard let http = response as? HTTPURLResponse else { throw TransportError.unreachable("not an HTTP response") }
        return http
    }

    static func headers(_ response: HTTPURLResponse) -> [String: String] {
        var out: [String: String] = [:]
        for (key, value) in response.allHeaderFields {
            if let k = key as? String { out[k] = "\(value)" }
        }
        return out
    }

    /// URLSession's failures as LinkKit's: the pin first, then cancellation, then
    /// everything else is "unreachable".
    static func map(_ error: Error, _ check: PinCheck) -> Error {
        if check.mismatch { return TransportError.pinMismatch }
        if error is CancellationError || error is TransportError { return error }
        if let u = error as? URLError {
            if u.code == .cancelled, Task.isCancelled { return CancellationError() }
            return TransportError.unreachable("URLError \(u.code.rawValue)")
        }
        return TransportError.unreachable(String(describing: type(of: error)))
    }
}

/// The event stream's task delegate: the pin check, the response as soon as its headers
/// arrive (`response()`), then the body's chunks into `chunks` until the task ends.
final class LineStreamDelegate: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    let check: PinCheck
    private let chunks: AsyncThrowingStream<Data, Error>.Continuation
    private let lock = NSLock()
    private var head: Result<URLResponse, Error>?
    private var waiting: CheckedContinuation<URLResponse, Error>?

    init(check: PinCheck, chunks: AsyncThrowingStream<Data, Error>.Continuation) {
        self.check = check
        self.chunks = chunks
    }

    /// The response's status and headers, or the error that ended the task before them.
    func response() async throws -> URLResponse {
        try await withCheckedThrowingContinuation { (c: CheckedContinuation<URLResponse, Error>) in
            lock.lock()
            if let head {
                lock.unlock()
                c.resume(with: head)
            } else {
                waiting = c
                lock.unlock()
            }
        }
    }

    private func settle(_ result: Result<URLResponse, Error>) {
        lock.lock()
        guard head == nil else {
            lock.unlock()
            return
        }
        head = result
        let c = waiting
        waiting = nil
        lock.unlock()
        c?.resume(with: result)
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didReceive challenge: URLAuthenticationChallenge) async -> (URLSession.AuthChallengeDisposition, URLCredential?) {
        await check.urlSession(session, task: task, didReceive: challenge)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse, completionHandler: @escaping @Sendable (URLSession.ResponseDisposition) -> Void) {
        settle(.success(response))
        completionHandler(.allow)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        chunks.yield(data)
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        settle(.failure(error ?? URLError(.badServerResponse)))
        if let error {
            chunks.finish(throwing: error)
        } else {
            chunks.finish()
        }
    }
}

/// Reads a server's pin without trusting it (enrollment by hand): connects, takes the
/// pin from the TLS handshake and cancels it there, so no request is ever sent.
enum PinProbe {
    static func pin(of base: URL, timeout: TimeInterval = 10) async throws -> String {
        let session = URLSession(configuration: PinnedTransport.configuration())
        defer { session.invalidateAndCancel() }
        let check = PinCheck(.probe)
        var request = URLRequest(url: base.appendingPathComponent("v1/health"), cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: timeout)
        request.httpMethod = "GET"
        do {
            _ = try await session.data(for: request, delegate: check)
        } catch {
            if error is CancellationError || Task.isCancelled { throw CancellationError() }
        }
        guard let pin = check.presented else { throw TransportError.unreachable("no server certificate") }
        return pin
    }
}

/// LinkKit's `Connector`: pinned API clients and the pin probe.
struct URLSessionConnector: Connector {
    func api(base: URL, pin: String, token: @escaping @Sendable () -> String?) -> LinkAPI {
        LinkAPI(baseURL: base, transport: PinnedTransport(pin: pin), token: token)
    }

    func probePin(base: URL) async throws -> String {
        try await PinProbe.pin(of: base)
    }

    func probePin(base: URL, timeout: TimeInterval) async throws -> String {
        try await PinProbe.pin(of: base, timeout: timeout)
    }
}
