import Foundation
@testable import LinkKit

/// A transport that answers from a script and records what was sent.
final class FakeTransport: HTTPTransport, @unchecked Sendable {
    private let lock = NSLock()
    private var answers: [(match: String, host: String?, result: Result<HTTPResponse, Error>)] = []
    private var lineAnswers: [Result<HTTPLineStream, Error>] = []
    private var holds: [(match: String, gate: Gate)] = []
    private(set) var sent: [HTTPRequest] = []

    /// The next request whose "METHOD path" starts with `match` waits for `gate` before it's answered.
    func hold(_ match: String, until gate: Gate) {
        lock.lock(); defer { lock.unlock() }
        holds.append((match, gate))
    }

    /// Answers the next request whose "METHOD path" starts with `match` (first match wins, used once);
    /// with `host`, only a request to that host.
    func answer(_ match: String, status: Int = 200, fixture: String? = nil, body: String = "", headers: [String: String] = [:], host: String? = nil) {
        let data = fixture.map { try! Repo.fixture($0) } ?? Data(body.utf8)
        lock.lock(); defer { lock.unlock() }
        answers.append((match, host, .success(HTTPResponse(status: status, headers: headers, body: data))))
    }

    func fail(_ match: String, _ error: Error, host: String? = nil) {
        lock.lock(); defer { lock.unlock() }
        answers.append((match, host, .failure(error)))
    }

    /// `open`: the stream stays open after `lines` (until its reader stops).
    func stream(status: Int = 200, lines: [String], thenFail error: Error? = nil, errorBody: String = "", open: Bool = false) {
        let s = AsyncThrowingStream<String, Error> { c in
            for l in lines { c.yield(l) }
            if !open { c.finish(throwing: error) }
        }
        lock.lock(); defer { lock.unlock() }
        lineAnswers.append(.success(HTTPLineStream(status: status, errorBody: Data(errorBody.utf8), lines: s)))
    }

    /// The next event stream fails to open.
    func failStream(_ error: Error) {
        lock.lock(); defer { lock.unlock() }
        lineAnswers.append(.failure(error))
    }

    var requests: [HTTPRequest] { lock.lock(); defer { lock.unlock() }; return sent }

    func send(_ request: HTTPRequest) async throws -> HTTPResponse {
        let key = "\(request.method) \(request.url.path)"
        let gate: Gate? = {
            lock.lock(); defer { lock.unlock() }
            sent.append(request)
            guard let i = holds.firstIndex(where: { key.hasPrefix($0.match) }) else { return nil }
            return holds.remove(at: i).gate
        }()
        if let gate { await gate.wait() }
        let result: Result<HTTPResponse, Error>? = {
            lock.lock(); defer { lock.unlock() }
            guard let i = answers.firstIndex(where: { key.hasPrefix($0.match) && ($0.host == nil || $0.host == request.url.host) }) else { return nil }
            return answers.remove(at: i).result
        }()
        guard let result else { throw TransportError.unreachable("no scripted answer for \(key)") }
        return try result.get()
    }

    func openLines(_ request: HTTPRequest) async throws -> HTTPLineStream {
        let result: Result<HTTPLineStream, Error>? = {
            lock.lock(); defer { lock.unlock() }
            sent.append(request)
            return lineAnswers.isEmpty ? nil : lineAnswers.removeFirst()
        }()
        guard let result else { throw TransportError.unreachable("no scripted stream") }
        return try result.get()
    }
}

/// Log lines as the model writes them.
final class LogLines: @unchecked Sendable {
    private let lock = NSLock()
    private var _all: [String] = []

    var all: [String] { lock.withLock { _all } }

    func add(_ line: String) { lock.withLock { _all.append(line) } }
}
