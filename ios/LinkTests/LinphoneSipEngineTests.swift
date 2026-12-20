import AVFoundation
import LinkKit
import Network
import XCTest
@testable import Link

/// Linphone on the simulator against small SIP listeners on 127.0.0.1: what the join
/// INVITE looks like, TCP first and UDP after a refused TCP connection, the deadline,
/// and the codec preference.
@MainActor
final class LinphoneSipEngineTests: XCTestCase {
    private var engine: LinphoneSipEngine!
    private var servers: [TestSipServer] = []
    private var legs: [SipLeg?] = []
    /// Quality reports made: only for legs that connected.
    private var reports: [(callId: String, report: CallQualityReport)] = []

    override func setUp() async throws {
        engine = LinphoneSipEngine(userAgentVersion: "test", verbose: true)
        engine.onLegChange = { [weak self] leg in self?.legs.append(leg) }
        engine.onQuality = { [weak self] id, report in self?.reports.append((id, report)) }
    }

    override func tearDown() async throws {
        engine.stopNow()
        servers.forEach { $0.stop() }
    }

    private func config(port: UInt16) -> SipConfig {
        SipConfig(host: "127.0.0.1", port: Int(port), username: "dev-0b6c3f8e", password: "pw", realm: "link", transports: ["tcp", "udp"])
    }

    private func server(udp: Bool, answer: String?, challenge: Bool = false) async throws -> (TestSipServer, UInt16) {
        let s = try TestSipServer(udp: udp, answer: answer, challenge: challenge)
        servers.append(s)
        return (s, try await s.start())
    }

    /// Linphone keeps no database (chats, call logs, friends, LIME, ZRTP): the join URIs
    /// carry one-time tokens.
    func testLeavesNoDatabases() async throws {
        let dir = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0].appendingPathComponent("linphone")
        try? FileManager.default.removeItem(at: dir)
        let fresh = LinphoneSipEngine(userAgentVersion: "test", verbose: true)
        let (tcp, port) = try await server(udp: false, answer: "403 Forbidden")
        fresh.join(config(port: port), extension: "attach0123456789abcdef0123456789abcdef", callId: Fixtures.callId, deadline: Date().addingTimeInterval(8))
        await waitUntil(6, "INVITE over TCP") { tcp.requests.contains { $0.hasPrefix("INVITE ") } }
        await waitUntil(6, "leg failed") { fresh.leg?.state == .failed }
        fresh.stopNow()
        let files = (FileManager.default.enumerator(atPath: dir.path)?.allObjects as? [String]) ?? []
        let databases = files.filter { $0.hasSuffix(".db") || $0.hasSuffix(".sqlite3") }
        XCTAssertEqual(databases, [], "files: \(files)")
    }

    func testCodecsInOrderOthersOff() throws {
        XCTAssertEqual(LinphoneSipEngine.codecs, ["opus", "g722", "pcma"])
        XCTAssertEqual(try engine.enabledCodecs(), ["opus", "g722", "pcma"])
    }

    /// Voice marked EF and SIP CS3, the adaptive jitter buffer from 100 ms, and Opus
    /// asking for in-band FEC.
    func testMediaSettings() throws {
        let m = try engine.mediaSettings()
        XCTAssertEqual(m.audioDscp, 46)
        XCTAssertEqual(m.sipDscp, 24)
        XCTAssertTrue(m.adaptiveJitter)
        XCTAssertEqual(m.jitterMs, 100)
        // Again after a stop and a start, as between calls.
        engine.stopNow()
        let again = try engine.mediaSettings()
        XCTAssertEqual(again.audioDscp, 46)
        XCTAssertEqual(again.sipDscp, 24)
        let fmtp = try XCTUnwrap(m.opusRecvFmtp)
        XCTAssertTrue(fmtp.split(separator: ";").map { $0.trimmingCharacters(in: .whitespaces) }.contains("useinbandfec=1"), fmtp)
    }

    func testInbandFecKeepsOtherOpusParameters() {
        XCTAssertEqual(LinphoneSipEngine.withInbandFec(nil), "useinbandfec=1")
        XCTAssertEqual(LinphoneSipEngine.withInbandFec(""), "useinbandfec=1")
        XCTAssertEqual(LinphoneSipEngine.withInbandFec("useinbandfec=1"), "useinbandfec=1")
        XCTAssertEqual(LinphoneSipEngine.withInbandFec("maxplaybackrate=16000; useinbandfec=0;stereo=0"), "maxplaybackrate=16000; stereo=0; useinbandfec=1")
    }

    func testTransports() {
        XCTAssertEqual(LinphoneSipEngine.transports(["tcp", "udp"]), ["tcp", "udp"])
        XCTAssertEqual(LinphoneSipEngine.transports(["UDP"]), ["udp"])
        XCTAssertEqual(LinphoneSipEngine.transports(["tls", "tcp", "tcp"]), ["tcp"])
        XCTAssertEqual(LinphoneSipEngine.transports([]), ["tcp", "udp"])
    }

    /// The join goes over TCP to `sip:<extension>@host:port` with X-Link-Call-Id and the
    /// device's identity; a SIP refusal fails the leg without trying UDP.
    func testJoinOverTCP() async throws {
        let (tcp, port) = try await server(udp: false, answer: "403 Forbidden")
        let callId = Fixtures.callId
        engine.join(config(port: port), extension: "attach0123456789abcdef0123456789abcdef", callId: callId, deadline: Date().addingTimeInterval(8))
        XCTAssertEqual(engine.leg?.state, .dialing)
        await waitUntil(6, "INVITE over TCP") { tcp.requests.contains { $0.hasPrefix("INVITE ") } }
        let invite = try XCTUnwrap(tcp.requests.first { $0.hasPrefix("INVITE ") })
        XCTAssertTrue(invite.hasPrefix("INVITE sip:attach0123456789abcdef0123456789abcdef@127.0.0.1:\(port);transport=tcp SIP/2.0"), invite)
        XCTAssertEqual(TestSipServer.header("X-Link-Call-Id", in: invite), callId)
        XCTAssertTrue(TestSipServer.header("From", in: invite)?.contains("sip:dev-0b6c3f8e@127.0.0.1") == true, invite)
        XCTAssertTrue(TestSipServer.header("User-Agent", in: invite)?.hasPrefix("Link-iOS/test") == true, invite)
        // Unregistered, the Contact is the connection's own address: enough for Asterisk's
        // in-dialog requests (rewrite_contact and force_rport are on for mobile endpoints).
        XCTAssertTrue(TestSipServer.header("Contact", in: invite)?.hasPrefix("<sip:127.0.0.1:") == true, invite)

        await waitUntil(6, "leg failed") { engine.leg?.state == .failed }
        XCTAssertEqual(engine.leg?.failure, "SIP 403")
        XCTAssertEqual(engine.leg?.callId, callId)
        XCTAssertEqual(legs.first??.state, .dialing)
        XCTAssertTrue(reports.isEmpty, "a refused join never connected: no quality report")
    }

    /// Nothing on TCP: the join goes again over UDP; with no answer there either, the leg
    /// fails at the deadline.
    func testFallsBackToUDPThenGivesUpAtTheDeadline() async throws {
        let (udp, port) = try await server(udp: true, answer: nil)
        let started = Date()
        engine.join(config(port: port), extension: "attachffff", callId: Fixtures.callId, deadline: started.addingTimeInterval(5))
        await waitUntil(5, "INVITE over UDP") { udp.requests.contains { $0.hasPrefix("INVITE ") } }
        let invite = try XCTUnwrap(udp.requests.first { $0.hasPrefix("INVITE ") })
        XCTAssertTrue(invite.hasPrefix("INVITE sip:attachffff@127.0.0.1:\(port);transport=udp SIP/2.0"), invite)
        XCTAssertEqual(TestSipServer.header("X-Link-Call-Id", in: invite), Fixtures.callId)

        await waitUntil(8, "leg failed at the deadline") { engine.leg?.state == .failed }
        XCTAssertEqual(engine.leg?.failure, "no answer in time")
        XCTAssertGreaterThanOrEqual(Date().timeIntervalSince(started), 4.5)
        XCTAssertTrue(reports.isEmpty, "no quality report for a join without an answer")
    }

    /// Settings › Check connection: one REGISTER, then the unregister (expires 0); nothing
    /// stays registered.
    func testCheckAccountRegistersOnceThenUnregisters() async throws {
        let (registrar, port) = try await server(udp: false, answer: "200 OK")
        let ok = await engine.checkAccount(config(port: port))
        XCTAssertTrue(ok)
        await waitUntil(5, "unregister") { registrar.requests.filter { $0.hasPrefix("REGISTER ") }.count >= 2 }
        let registers = registrar.requests.filter { $0.hasPrefix("REGISTER ") }
        // The Request-URI names the domain (RFC 3261 10.2); it went to the server over TCP.
        XCTAssertTrue(registers[0].hasPrefix("REGISTER sip:127.0.0.1 SIP/2.0"), registers[0])
        XCTAssertTrue(TestSipServer.header("Via", in: registers[0])?.hasPrefix("SIP/2.0/TCP") == true, registers[0])
        XCTAssertTrue(TestSipServer.header("From", in: registers[0])?.contains("sip:dev-0b6c3f8e@127.0.0.1") == true)
        let last = try XCTUnwrap(registers.last)
        let expires = TestSipServer.header("Expires", in: last) ?? TestSipServer.header("Contact", in: last) ?? ""
        XCTAssertTrue(expires == "0" || expires.contains("expires=0"), last)
    }

    /// Settings › Server address: after an account was checked at one address, a join and a
    /// check for another (here another port of the same host) get an account of their own and
    /// go there; nothing is routed through the first address's account.
    func testAnotherAddressGetsItsOwnAccount() async throws {
        let (first, firstPort) = try await server(udp: false, answer: "200 OK")
        let ok = await engine.checkAccount(config(port: firstPort))
        XCTAssertTrue(ok)
        let (second, secondPort) = try await server(udp: false, answer: "403 Forbidden")
        engine.join(config(port: secondPort), extension: "attach0123456789abcdef0123456789abcdef", callId: Fixtures.callId, deadline: Date().addingTimeInterval(8))
        await waitUntil(6, "INVITE at the new address") { second.requests.contains { $0.hasPrefix("INVITE ") } }
        let invite = try XCTUnwrap(second.requests.first { $0.hasPrefix("INVITE ") })
        XCTAssertTrue(invite.hasPrefix("INVITE sip:attach0123456789abcdef0123456789abcdef@127.0.0.1:\(secondPort);transport=tcp SIP/2.0"), invite)
        await waitUntil(6, "leg failed") { engine.leg?.state == .failed }
        XCTAssertFalse(first.requests.contains { $0.hasPrefix("INVITE ") }, "nothing went to the first address")
        engine.reset()

        let refused = await engine.checkAccount(config(port: secondPort))
        XCTAssertFalse(refused, "the second address answered for itself")
        XCTAssertTrue(second.requests.contains { $0.hasPrefix("REGISTER ") })
    }

    func testCheckAccountRefused() async throws {
        let (_, port) = try await server(udp: false, answer: "403 Forbidden")
        let ok = await engine.checkAccount(config(port: port))
        XCTAssertFalse(ok)
    }

    /// A ringing call gets SIP ready: the core starts with nothing sent (no REGISTER), a call
    /// that ends without a join stops it again, and a join after a warm-up goes out as usual.
    func testWarmUpSendsNothingAndStopsWhenTheCallEnds() async throws {
        let (tcp, port) = try await server(udp: false, answer: "403 Forbidden")
        engine.warmUp(config(port: port))
        XCTAssertTrue(engine.coreRunning)
        XCTAssertNil(engine.leg)
        try await Task.sleep(nanoseconds: 500_000_000)
        XCTAssertEqual(tcp.requests, [], "warming up sends nothing")
        engine.reset()
        await waitUntil(5, "core stopped") { !engine.coreRunning }

        engine.warmUp(config(port: port))
        engine.join(config(port: port), extension: "attach0123456789abcdef0123456789abcdef", callId: Fixtures.callId, deadline: Date().addingTimeInterval(8))
        await waitUntil(6, "INVITE over TCP") { tcp.requests.contains { $0.hasPrefix("INVITE ") } }
        let invite = try XCTUnwrap(tcp.requests.first { $0.hasPrefix("INVITE ") })
        XCTAssertTrue(invite.hasPrefix("INVITE sip:attach0123456789abcdef0123456789abcdef@127.0.0.1:\(port);transport=tcp SIP/2.0"), invite)
        XCTAssertTrue(TestSipServer.header("From", in: invite)?.contains("sip:dev-0b6c3f8e@127.0.0.1") == true, "the device's identity after a restart: \(invite)")
        XCTAssertFalse(tcp.requests.contains { $0.hasPrefix("REGISTER ") })
        await waitUntil(6, "leg failed") { engine.leg?.state == .failed }
    }

    /// The core stops a moment after each call and Linphone's stop drops its accounts and
    /// passwords. Every later join must still go out as the device (not Linphone's default
    /// `sip:mobile@…`, which Asterisk refused as InvalidAccountID) and answer the challenge
    /// with the device's credentials.
    func testEveryJoinAfterACoreRestartUsesTheDeviceAccount() async throws {
        let (tcp, port) = try await server(udp: false, answer: "403 Forbidden", challenge: true)
        for round in 1...2 {
            let before = tcp.requests.count
            engine.join(config(port: port), extension: "attach0123456789abcdef0123456789abcdef", callId: Fixtures.callId, deadline: Date().addingTimeInterval(8))
            await waitUntil(6, "INVITE answering the challenge, round \(round)") {
                tcp.requests.dropFirst(before).contains { $0.hasPrefix("INVITE ") && TestSipServer.header("Authorization", in: $0) != nil }
            }
            let invites = tcp.requests.dropFirst(before).filter { $0.hasPrefix("INVITE ") }
            for invite in invites {
                XCTAssertTrue(TestSipServer.header("From", in: invite)?.contains("sip:dev-0b6c3f8e@127.0.0.1") == true, "round \(round): \(invite)")
            }
            let authorized = try XCTUnwrap(invites.first { TestSipServer.header("Authorization", in: $0) != nil })
            let authorization = try XCTUnwrap(TestSipServer.header("Authorization", in: authorized))
            XCTAssertTrue(authorization.contains("username=\"dev-0b6c3f8e\""), "round \(round): \(authorization)")
            XCTAssertTrue(authorization.contains("realm=\"link\""), "round \(round): \(authorization)")
            await waitUntil(6, "leg failed, round \(round)") { engine.leg?.state == .failed }
            XCTAssertEqual(engine.leg?.failure, "SIP 403")
            engine.reset()
            await waitUntil(5, "core stopped, round \(round)") { !engine.coreRunning }
        }
    }

    func testTheAccountIsMadeAgainAfterEveryStart() {
        let a = SipConfig(host: "10.0.0.1", port: 5060, username: "dev-0b6c3f8e", password: "pw", realm: "link", transports: ["tcp"])
        var b = a
        b.host = "100.64.0.1"
        XCTAssertFalse(LinphoneSipEngine.needsAccount(wasOn: true, kept: a, wanted: a))
        XCTAssertTrue(LinphoneSipEngine.needsAccount(wasOn: false, kept: a, wanted: a), "a stopped core dropped its account")
        XCTAssertTrue(LinphoneSipEngine.needsAccount(wasOn: true, kept: a, wanted: b))
        XCTAssertTrue(LinphoneSipEngine.needsAccount(wasOn: true, kept: nil, wanted: a))
        XCTAssertEqual(LinphoneSipEngine.identity(a), "sip:dev-0b6c3f8e@10.0.0.1")
    }

    /// Muted before the leg's media starts (asked for while Link answered or handed the call
    /// over): the join's call is muted, also the one over UDP after TCP was refused, and the leg
    /// says so. A new join starts unmuted.
    func testAMuteBeforeTheMediaHoldsForTheWholeJoin() async throws {
        let (udp, port) = try await server(udp: true, answer: nil)
        engine.join(config(port: port), extension: "attachffff", callId: Fixtures.callId, deadline: Date().addingTimeInterval(8))
        engine.setMuted(true)
        XCTAssertEqual(engine.leg?.muted, true)
        await waitUntil(5, "INVITE over UDP") { udp.requests.contains { $0.hasPrefix("INVITE ") } }
        XCTAssertEqual(engine.callMicrophoneMuted, true, "the call over UDP is muted too")
        XCTAssertEqual(engine.leg?.muted, true)
        engine.hangup()
        await waitUntil(5, "leg over") { engine.leg?.isOver == true }

        engine.join(config(port: port), extension: "attachffff", callId: Fixtures.callId, deadline: Date().addingTimeInterval(8))
        XCTAssertEqual(engine.leg?.muted, false)
        XCTAssertNotEqual(engine.callMicrophoneMuted, true, "a new join starts unmuted")
    }

    /// Hanging up before any answer ends the leg (CANCEL or a dropped attempt).
    func testHangupWhileDialing() async throws {
        let (udp, port) = try await server(udp: true, answer: nil)
        var c = config(port: port)
        c.transports = ["udp"]
        engine.join(c, extension: "attachffff", callId: Fixtures.callId, deadline: Date().addingTimeInterval(10))
        await waitUntil(5, "INVITE over UDP") { udp.requests.contains { $0.hasPrefix("INVITE ") } }
        engine.hangup()
        await waitUntil(5, "leg over") { engine.leg?.isOver == true }
        engine.reset()
        await waitUntil(5, "leg cleared after release") {
            engine.reset()
            return engine.leg == nil
        }
        XCTAssertTrue(reports.isEmpty, "hung up before it connected: no quality report")
    }

    /// How a connected leg ended, for its quality report.
    func testTheQualityReportsEnd() {
        let end = LinphoneSipEngine.qualityEnd(error:transportReason:networkDown:audioInterrupted:)
        XCTAssertEqual(end(false, false, false, false), .normal, "either side hung up")
        XCTAssertEqual(end(true, true, false, false), .network, "the connection broke")
        XCTAssertEqual(end(false, true, false, false), .audio, "no RTP while the network stayed up")
        XCTAssertEqual(end(true, true, false, true), .network, "the network before the audio")
        XCTAssertEqual(end(false, false, true, false), .network, "no network when it ended")
        XCTAssertEqual(end(false, false, false, true), .audio, "iOS had taken the audio and not given it back")
        XCTAssertEqual(end(true, false, false, false), .unknown, "another failure")
    }

    /// The network's kind for the report's network changes: through Tailscale (a tunnel, "other")
    /// the interface under it; nothing else of the network.
    func testNetworkKinds() {
        let kind = LinphoneSipEngine.networkKind(satisfied:used:available:)
        XCTAssertEqual(kind(true, [.wifi], [.wifi, .cellular]), .wifi)
        XCTAssertEqual(kind(true, [.cellular], [.cellular]), .cellular)
        XCTAssertEqual(kind(true, [.wiredEthernet], [.wiredEthernet]), .wired)
        XCTAssertEqual(kind(true, [], [.other, .cellular]), .cellular, "Tailscale over cellular")
        XCTAssertEqual(kind(true, [], [.other, .wifi, .cellular]), .wifi, "Tailscale over Wi-Fi")
        XCTAssertEqual(kind(true, [], [.loopback]), .other)
        XCTAssertEqual(kind(false, [.wifi], [.wifi]), NetworkKind.none)
    }

    /// The speaker toggle: the audio session is overridden only when it isn't where the
    /// call screen asked (CallKit's session may not have followed Linphone's device).
    func testTheSessionFollowsTheSpeakerToggle() {
        XCTAssertEqual(LinphoneSipEngine.portOverride(want: .speaker, now: .earpiece), .speaker)
        XCTAssertEqual(LinphoneSipEngine.portOverride(want: .speaker, now: nil), .speaker)
        XCTAssertNil(LinphoneSipEngine.portOverride(want: .speaker, now: .speaker))
        XCTAssertEqual(LinphoneSipEngine.portOverride(want: .earpiece, now: .speaker), AVAudioSession.PortOverride.none)
        XCTAssertNil(LinphoneSipEngine.portOverride(want: .earpiece, now: .earpiece))
        XCTAssertNil(LinphoneSipEngine.portOverride(want: .bluetooth, now: .speaker), "headsets are Linphone's")
    }
}
