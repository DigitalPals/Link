import Foundation
import Network
import Security
import XCTest

/// A self-signed P-256 certificate made at run time, with its private key in the test
/// host's keychain (no key material is committed). `spki` is built here, independently of
/// LinkKit's certificate parser, so the expected pin doesn't come from the code under test.
struct TestIdentity {
    let identity: SecIdentity
    let certificateDER: Data
    let spki: Data
    let label: String

    static func make(_ label: String = "nl.digitalpals.link.tests.tls-\(UUID().uuidString)") throws -> TestIdentity {
        let tag = Data(label.utf8)
        let attributes: [String: Any] = [
            kSecAttrKeyType as String: kSecAttrKeyTypeECSECPrimeRandom,
            kSecAttrKeySizeInBits as String: 256,
            kSecPrivateKeyAttrs as String: [kSecAttrIsPermanent as String: true, kSecAttrApplicationTag as String: tag],
        ]
        var error: Unmanaged<CFError>?
        guard let key = SecKeyCreateRandomKey(attributes as CFDictionary, &error) else { throw error!.takeRetainedValue() as Error }
        guard let publicKey = SecKeyCopyPublicKey(key),
              let point = SecKeyCopyExternalRepresentation(publicKey, &error) as Data?
        else { throw error!.takeRetainedValue() as Error }

        // SubjectPublicKeyInfo for id-ecPublicKey / prime256v1, then the uncompressed point.
        let spki = DERBuild.hex("3059301306072a8648ce3d020106082a8648ce3d030107034200") + point
        let ecdsaSHA256 = DERBuild.seq(DERBuild.hex("06082a8648ce3d040302"))
        let name = DERBuild.seq(DERBuild.set(DERBuild.seq(DERBuild.hex("0603550403") + DERBuild.tlv(0x0C, Data("link test".utf8)))))
        let validity = DERBuild.seq(DERBuild.tlv(0x17, Data("250101000000Z".utf8)) + DERBuild.tlv(0x17, Data("491231235959Z".utf8)))
        let tbs = DERBuild.seq(
            DERBuild.hex("a003020102") // v3
                + DERBuild.tlv(0x02, Data([0x01]))
                + ecdsaSHA256 + name + validity + name + spki
        )
        guard let signature = SecKeyCreateSignature(key, .ecdsaSignatureMessageX962SHA256, tbs as CFData, &error) as Data? else {
            throw error!.takeRetainedValue() as Error
        }
        let der = DERBuild.seq(tbs + ecdsaSHA256 + DERBuild.tlv(0x03, Data([0x00]) + signature))
        guard let certificate = SecCertificateCreateWithData(nil, der as CFData) else {
            throw NSError(domain: "TestIdentity", code: 1, userInfo: [NSLocalizedDescriptionKey: "certificate not accepted"])
        }
        let add: [String: Any] = [kSecClass as String: kSecClassCertificate, kSecValueRef as String: certificate, kSecAttrLabel as String: label]
        let status = SecItemAdd(add as CFDictionary, nil)
        guard status == errSecSuccess else { throw NSError(domain: NSOSStatusErrorDomain, code: Int(status)) }

        var found: CFTypeRef?
        let query: [String: Any] = [kSecClass as String: kSecClassIdentity, kSecReturnRef as String: true, kSecMatchLimit as String: kSecMatchLimitAll]
        _ = SecItemCopyMatching(query as CFDictionary, &found)
        let identities = (found as? [SecIdentity]) ?? []
        for identity in identities {
            var cert: SecCertificate?
            if SecIdentityCopyCertificate(identity, &cert) == errSecSuccess, let cert, SecCertificateCopyData(cert) as Data == der {
                return TestIdentity(identity: identity, certificateDER: der, spki: spki, label: label)
            }
        }
        throw NSError(domain: "TestIdentity", code: 2, userInfo: [NSLocalizedDescriptionKey: "identity not found in the keychain"])
    }

    func remove() {
        SecItemDelete([kSecClass as String: kSecClassCertificate, kSecAttrLabel as String: label] as CFDictionary)
        SecItemDelete([kSecClass as String: kSecClassKey, kSecAttrApplicationTag as String: Data(label.utf8)] as CFDictionary)
    }
}

enum DERBuild {
    static func tlv(_ tag: UInt8, _ content: Data) -> Data {
        var out = Data([tag])
        let n = content.count
        if n < 0x80 {
            out.append(UInt8(n))
        } else if n <= 0xFF {
            out.append(contentsOf: [0x81, UInt8(n)])
        } else {
            out.append(contentsOf: [0x82, UInt8(n >> 8), UInt8(n & 0xFF)])
        }
        return out + content
    }

    static func seq(_ content: Data) -> Data { tlv(0x30, content) }
    static func set(_ content: Data) -> Data { tlv(0x31, content) }

    static func hex(_ s: String) -> Data {
        var out = Data()
        var i = s.startIndex
        while i < s.endIndex {
            let j = s.index(i, offsetBy: 2)
            out.append(UInt8(s[i..<j], radix: 16)!)
            i = j
        }
        return out
    }
}

/// An HTTPS server on 127.0.0.1 that answers every request with `response` and closes;
/// with `then`, each of those pieces follows in its own write a moment later first.
final class TestTLSServer: @unchecked Sendable {
    private let listener: NWListener
    private let queue = DispatchQueue(label: "nl.digitalpals.link.tests.tls")
    private let response: Data
    private let pieces: [Data]
    private let lock = NSLock()
    private var _requests: [String] = []
    private var _handshakes = 0

    /// The request heads (request line and headers) received.
    var requests: [String] { lock.withLock { _requests } }

    init(identity: SecIdentity, response: String, then pieces: [String] = []) throws {
        let tls = NWProtocolTLS.Options()
        sec_protocol_options_set_local_identity(tls.securityProtocolOptions, sec_identity_create(identity)!)
        sec_protocol_options_set_min_tls_protocol_version(tls.securityProtocolOptions, .TLSv12)
        let params = NWParameters(tls: tls)
        params.requiredInterfaceType = .loopback
        listener = try NWListener(using: params, on: .any)
        self.response = Data(response.utf8)
        self.pieces = pieces.map { Data($0.utf8) }
    }

    /// Starts listening; returns the port.
    func start() async throws -> UInt16 {
        listener.newConnectionHandler = { [weak self] connection in
            guard let self else { return }
            connection.start(queue: self.queue)
            self.serve(connection, Data())
        }
        return try await withCheckedThrowingContinuation { continuation in
            let once = Once()
            listener.stateUpdateHandler = { [listener] state in
                switch state {
                case .ready: if once.first() { continuation.resume(returning: listener.port!.rawValue) }
                case .failed(let e): if once.first() { continuation.resume(throwing: e) }
                default: break
                }
            }
            listener.start(queue: queue)
        }
    }

    func stop() { listener.cancel() }

    private func serve(_ connection: NWConnection, _ buffer: Data) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 65_536) { [weak self] data, _, done, error in
            guard let self else { return }
            let all = buffer + (data ?? Data())
            if let end = all.range(of: Data("\r\n\r\n".utf8)) {
                self.lock.withLock { self._requests.append(String(decoding: all[..<end.lowerBound], as: UTF8.self)) }
                self.send(connection, [self.response] + self.pieces)
            } else if error == nil, !done {
                self.serve(connection, all)
            } else {
                connection.cancel()
            }
        }
    }

    /// Writes the first piece, then the others 50 ms apart; closes after the last.
    private func send(_ connection: NWConnection, _ pieces: [Data]) {
        guard let first = pieces.first else { return }
        let rest = Array(pieces.dropFirst())
        if rest.isEmpty {
            connection.send(content: first, contentContext: .finalMessage, isComplete: true, completion: .contentProcessed { _ in
                connection.cancel()
            })
            return
        }
        connection.send(content: first, completion: .contentProcessed { [weak self] _ in
            self?.queue.asyncAfter(deadline: .now() + 0.05) { self?.send(connection, rest) }
        })
    }
}

/// A SIP "server" on 127.0.0.1 that records the requests it gets over TCP or UDP and
/// answers INVITEs and REGISTERs with `answer` (a status line such as "403 Forbidden"),
/// or not at all. With `challenge`, a request without credentials first gets Asterisk's
/// digest challenge (realm "link"), and only one with an Authorization header gets `answer`.
final class TestSipServer: @unchecked Sendable {
    let transport: String
    private let listener: NWListener
    private let queue = DispatchQueue(label: "nl.digitalpals.link.tests.sip")
    private let answer: String?
    private let challenge: Bool
    private let lock = NSLock()
    private var _requests: [String] = []

    var requests: [String] { lock.withLock { _requests } }

    init(udp: Bool, answer: String?, challenge: Bool = false) throws {
        transport = udp ? "udp" : "tcp"
        let params: NWParameters = udp ? .udp : .tcp
        params.requiredInterfaceType = .loopback
        listener = try NWListener(using: params, on: .any)
        self.answer = answer
        self.challenge = challenge
    }

    func start() async throws -> UInt16 {
        listener.newConnectionHandler = { [weak self] connection in
            guard let self else { return }
            connection.start(queue: self.queue)
            self.receive(connection, Data())
        }
        return try await withCheckedThrowingContinuation { continuation in
            let once = Once()
            listener.stateUpdateHandler = { [listener] state in
                switch state {
                case .ready: if once.first() { continuation.resume(returning: listener.port!.rawValue) }
                case .failed(let e): if once.first() { continuation.resume(throwing: e) }
                default: break
                }
            }
            listener.start(queue: queue)
        }
    }

    func stop() { listener.cancel() }

    private func receive(_ connection: NWConnection, _ buffer: Data) {
        let handle: @Sendable (Data?, NWConnection.ContentContext?, Bool, NWError?) -> Void = { [weak self] data, _, done, error in
            guard let self else { return }
            var all = buffer + (data ?? Data())
            while let end = all.range(of: Data("\r\n\r\n".utf8)) {
                let head = String(decoding: all[..<end.lowerBound], as: UTF8.self)
                var rest = all[end.upperBound...]
                let length = Self.header("Content-Length", in: head).flatMap { Int($0) } ?? 0
                if rest.count < length { break } // wait for the body
                rest = rest.dropFirst(length)
                all = Data(rest)
                self.lock.withLock { self._requests.append(head) }
                if head.hasPrefix("INVITE ") || head.hasPrefix("REGISTER "), let answer = self.answer {
                    let reply = self.challenge && Self.header("Authorization", in: head) == nil
                        ? Self.reply(to: head, status: "401 Unauthorized", extra: ["WWW-Authenticate: Digest realm=\"link\", nonce=\"linktestnonce\", algorithm=MD5"])
                        : Self.reply(to: head, status: answer)
                    connection.send(content: Data(reply.utf8), completion: .idempotent)
                }
            }
            if error == nil, !done || self.transport == "udp" { self.receive(connection, all) }
        }
        if transport == "udp" {
            connection.receiveMessage(completion: handle)
        } else {
            connection.receive(minimumIncompleteLength: 1, maximumLength: 65_536, completion: handle)
        }
    }

    static func header(_ name: String, in head: String) -> String? {
        for line in head.components(separatedBy: "\r\n") {
            guard let colon = line.firstIndex(of: ":") else { continue }
            if line[..<colon].trimmingCharacters(in: .whitespaces).caseInsensitiveCompare(name) == .orderedSame {
                return line[line.index(after: colon)...].trimmingCharacters(in: .whitespaces)
            }
        }
        return nil
    }

    static func reply(to head: String, status: String, extra: [String] = []) -> String {
        let lines = head.components(separatedBy: "\r\n")
        var out = ["SIP/2.0 \(status)"]
        for line in lines {
            let lower = line.lowercased()
            if lower.hasPrefix("via:") || lower.hasPrefix("from:") || lower.hasPrefix("call-id:") || lower.hasPrefix("cseq:") {
                out.append(line)
            } else if lower.hasPrefix("to:") {
                out.append(line + ";tag=linktest")
            } else if lower.hasPrefix("contact:"), head.hasPrefix("REGISTER "), status.hasPrefix("200") {
                let expires = header("Expires", in: head) ?? "60"
                out.append(line.contains("expires=") ? line : line + ";expires=\(expires)")
            }
        }
        out.append(contentsOf: extra)
        out.append("Content-Length: 0")
        return out.joined(separator: "\r\n") + "\r\n\r\n"
    }
}

/// True the first time only (a continuation resumes once).
final class Once: @unchecked Sendable {
    private let lock = NSLock()
    private var done = false

    func first() -> Bool {
        lock.withLock {
            if done { return false }
            done = true
            return true
        }
    }
}

/// Waits (on the main actor, letting its run loop turn) until `condition` holds.
@MainActor
func waitUntil(_ seconds: Double, _ what: String = "condition", file: StaticString = #filePath, line: UInt = #line, _ condition: () -> Bool) async {
    let end = Date().addingTimeInterval(seconds)
    while !condition() {
        if Date() > end {
            XCTFail("timed out waiting for \(what)", file: file, line: line)
            return
        }
        try? await Task.sleep(nanoseconds: 20_000_000)
    }
}
