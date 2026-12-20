import AVFoundation
import Foundation
import LinkKit
import Network
@preconcurrency import linphonesw

/// Linphone SDK behind LinkKit's `SipEngine`.
///
/// One Core for the app's life, created on first use. It runs only for a call or an
/// account check and stops again when idle, so nothing listens and nothing is registered
/// between calls: a join is a plain INVITE with digest credentials. CallKit owns the audio
/// session (`callkitEnabled`): Linphone starts its audio when CallKit's `didActivate`
/// arrives through `audioSession(active:)`.
///
/// Linphone iterates on the main run loop, so its callbacks arrive on the main actor.
@MainActor
final class LinphoneSipEngine: SipEngine {
    /// Opus (with in-band FEC), then G.722, then G.711 A-law; every other codec off.
    static let codecs = ["opus", "g722", "pcma"]
    /// DSCP of the call's RTP: Expedited Forwarding (46), so Wi-Fi and routers that honour
    /// it queue voice first.
    static let audioDscp = 0x2e
    /// DSCP of SIP signalling: CS3 (24).
    static let sipDscp = 0x18
    /// The adaptive jitter buffer's starting size in milliseconds. Phone-to-server RTP
    /// arrives in bursts on Wi-Fi; a deeper start rides them out instead of crackling.
    static let jitterBufferMs = 100
    /// Milliseconds to establish a TCP connection before the join tries UDP.
    static let tcpConnectTimeoutMs = 4000
    /// Seconds a warmed-up core waits for its join before it stops again: longer than a call
    /// rings (`CallEngine.defaultRing`), for a call whose end never reaches `reset`.
    static let warmFor: Double = 60
    /// Failures that mean the INVITE never got an answer from the server: a refused or
    /// timed-out connection (belle-sip reports those as a local 503, reason IOError),
    /// no response, an unresolvable host. Another transport may work.
    static let transportReasons: [Reason] = [.IOError, .NoResponse, .ServerTimeout, .Unknown]
    /// Reasons a connected leg ended because its connection failed, not because someone hung up.
    static let networkReasons: [Reason] = [.IOError, .NoResponse, .ServerTimeout]

    private(set) var leg: SipLeg?
    var onLegChange: (@MainActor (SipLeg?) -> Void)?
    var onQuality: (@MainActor (String, CallQualityReport) -> Void)?

    private let userAgentVersion: String
    private let verbose: Bool
    private var core: Core?
    private var coreDelegate: CoreDelegateStub?
    private var account: Account?
    private var accountKey: SipConfig?
    /// The transport in the account's server address, so an unchanged one isn't set again.
    private var accountTransport: String?
    private var call: Call?
    /// The current call's last audio statistics, kept for the line logged at its end.
    private var quality = CallQuality()
    /// The current leg's output and network changes, and its quality report once it is over.
    private var meter = CallQualityMeter()
    /// The call id of the leg `meter` follows, from its connection until its report.
    private var meteredCallId: String?
    /// The phone's network now, by kind only; nil until the monitor's first answer.
    private var network: NetworkKind?
    private let pathMonitor = NWPathMonitor()
    private var attempt: Attempt?
    private var deadline: Task<Void, Never>?
    private var stopTimer: Task<Void, Never>?
    private var registration: CheckedContinuation<Bool, Never>?
    private var registrationTimeout: Task<Void, Never>?
    private var audioActive = false
    private var interrupted = false
    /// The earpiece or speaker the call screen picked, until the session goes inactive: the
    /// audio session must follow it (see `followRoute`).
    private var wantedRoute: RouteType?
    private var routeCheck: Task<Void, Never>?
    private var observers: [NSObjectProtocol] = []
    /// The microphone muted for the call's leg: kept for each Linphone call of the join (TCP, then
    /// UDP) and applied again when its media starts, so a mute asked for before the leg existed
    /// holds from the first packet.
    private var micMuted = false

    private struct Attempt {
        var config: SipConfig
        var ext: String
        var callId: String
        var deadline: Date
        var transports: [String]
        var index: Int
        /// A provisional or final answer came back: the server has the INVITE.
        var reachedServer = false
        var transport: String { transports[index] }
    }

    /// - Parameters:
    ///   - verbose: Linphone's warnings on the console (debug builds); release builds keep
    ///     only fatal messages, since Linphone's errors and traces carry the join URI.
    init(userAgentVersion: String, verbose: Bool) {
        self.userAgentVersion = userAgentVersion
        self.verbose = verbose
        observeAudioSession()
        observeNetwork()
    }

    deinit { pathMonitor.cancel() }

    // MARK: SipEngine

    func join(_ config: SipConfig, extension ext: String, callId: String, deadline: Date) {
        let transports = Self.transports(config.transports)
        if let stale = call {
            // A connected leg replaced before its end: its report goes now.
            finishQuality(quality, end: .unknown)
            try? stale.terminate()
        }
        attempt = nil
        call = nil
        micMuted = false
        quality = CallQuality()
        meter = CallQualityMeter()
        meteredCallId = nil
        publish(SipLeg(callId: callId, state: .dialing))
        place(Attempt(config: config, ext: ext, callId: callId, deadline: deadline, transports: transports, index: 0))
        self.deadline?.cancel()
        self.deadline = Task { @MainActor [weak self] in
            try? await Task.sleep(nanoseconds: UInt64(max(0, deadline.timeIntervalSinceNow) * 1_000_000_000))
            guard !Task.isCancelled else { return }
            self?.deadlinePassed(callId)
        }
    }

    func hangup() {
        guard let c = call else {
            if var l = leg, !l.isOver {
                l.state = .ended
                publish(l)
            }
            attempt = nil
            deadline?.cancel()
            return
        }
        do {
            try c.terminate()
        } catch {
            Log.sip.error("terminate failed: \(error.localizedDescription, privacy: .public)")
            finishQuality(quality, end: .unknown)
            call = nil
            attempt = nil
            if var l = leg, !l.isOver {
                l.state = .ended
                publish(l)
            }
            stopSoon()
        }
    }

    func setMuted(_ muted: Bool) {
        micMuted = muted
        call?.microphoneMuted = muted
        if var l = leg {
            l.muted = muted
            publish(l)
        }
    }

    func sendDtmf(_ digits: String) {
        guard let c = call, !digits.isEmpty else { return }
        do {
            try c.sendDtmfs(dtmfs: digits)
        } catch {
            // A sequence still playing: send each tone at once instead.
            for byte in digits.utf8 { try? c.sendDtmf(dtmf: CChar(bitPattern: byte)) }
        }
    }

    func selectRoute(_ routeId: String) {
        guard let c = call, let core else { return }
        let devices = core.audioDevices
        guard let out = devices.first(where: { $0.id == routeId }) else { return }
        c.outputAudioDevice = out
        // Bluetooth and wired headsets carry their own microphone; otherwise the phone's.
        let input = devices.first { $0.hasCapability(capability: .CapabilityRecord) && $0.type == out.type && $0.deviceName == out.deviceName }
            ?? devices.first { $0.hasCapability(capability: .CapabilityRecord) && $0.type == .Microphone }
        if let input { c.inputAudioDevice = input }
        let type = Self.routeType(out)
        Log.sip.info("audio route \(type?.rawValue ?? "other", privacy: .public) picked")
        wantedRoute = type
        publishRoutes()
        followRoute()
    }

    /// Makes iOS's route follow a pick of the earpiece or the speaker. CallKit owns the audio
    /// session, and Linphone's output device moves it with `overrideOutputAudioPort` when its
    /// audio unit runs; when the session is still inactive (CallKit activates it a moment
    /// later) or Linphone left the route where it was, the call would stay on the earpiece
    /// while the button says Speaker. So a moment after the pick, and again when CallKit
    /// activates the session, the session's current output is checked and overridden if it
    /// differs. Headsets are left to Linphone (their input is set with the output).
    private func followRoute() {
        routeCheck?.cancel()
        guard let want = wantedRoute, want == .speaker || want == .earpiece else { return }
        routeCheck = Task { @MainActor [weak self] in
            try? await Task.sleep(nanoseconds: 300_000_000)
            guard !Task.isCancelled, let self, self.call != nil, self.audioActive else { return }
            let session = AVAudioSession.sharedInstance()
            let now = session.currentRoute.outputs.first.flatMap { Self.routeType($0.portType) }
            guard let port = Self.portOverride(want: want, now: now) else { return }
            do {
                try session.overrideOutputAudioPort(port)
                Log.sip.notice("audio route \(want.rawValue, privacy: .public) set on the session (was \(now?.rawValue ?? "other", privacy: .public))")
            } catch {
                Log.sip.error("audio route \(want.rawValue, privacy: .public) not set (\((error as NSError).code, privacy: .public))")
            }
            self.publishRoutes()
        }
    }

    /// The override that puts the session on `want`, or nil when it is there already. Only
    /// the speaker needs one; back to the earpiece is "no override".
    static func portOverride(want: RouteType, now: RouteType?) -> AVAudioSession.PortOverride? {
        switch want {
        case .speaker:
            return now == .speaker ? nil : AVAudioSession.PortOverride.speaker
        case .earpiece:
            return now == .speaker ? AVAudioSession.PortOverride.none : nil
        case .bluetooth, .wired:
            return nil
        }
    }

    func checkAccount(_ config: SipConfig) async -> Bool {
        guard registration == nil else { return false }
        do {
            _ = try startedCore(config)
        } catch {
            Log.sip.error("account check: core didn't start: \(error.localizedDescription, privacy: .public)")
            return false
        }
        try? useTransport(Self.transports(config.transports)[0], config)
        guard let account, let params = account.params?.clone() else { return false }
        params.registerEnabled = true
        account.params = params
        let ok = await withCheckedContinuation { (continuation: CheckedContinuation<Bool, Never>) in
            registration = continuation
            registrationTimeout = Task { @MainActor [weak self] in
                try? await Task.sleep(nanoseconds: 10_000_000_000)
                guard !Task.isCancelled else { return }
                self?.registrationDone(false)
            }
        }
        // Unregister at once: Link never stays registered.
        if let p = account.params?.clone() {
            p.registerEnabled = false
            account.params = p
        }
        if call == nil { stopSoon(after: 4) }
        Log.sip.info("account check \(ok ? "ok" : "failed", privacy: .public)")
        return ok
    }

    func reset() {
        guard call == nil else { return }
        micMuted = false
        publish(nil)
        // A warmed-up core whose call ended without a join (declined, missed, cancelled,
        // answered elsewhere) stops now instead of at its time limit.
        if attempt == nil, registration == nil { stopSoon() }
    }

    /// Starts the core and its account for the coming join: no audio session (CallKit's
    /// `didActivate` still starts the audio) and no registration. Stops again after `warmFor`
    /// unless a join or an account check uses it first; `reset` stops it at the call's end.
    func warmUp(_ config: SipConfig) {
        guard call == nil, attempt == nil else { return }
        do {
            _ = try startedCore(config)
            try useTransport(Self.transports(config.transports)[0], config)
        } catch {
            Log.sip.error("warm-up: core didn't start: \(error.localizedDescription, privacy: .public)")
            return
        }
        if registration == nil { stopSoon(after: Self.warmFor) }
    }

    func audioSession(active: Bool) {
        audioActive = active
        if !active {
            interrupted = false
            wantedRoute = nil
            routeCheck?.cancel()
        }
        core?.activateAudioSession(activated: active)
        if active {
            followRoute()
            meter.route(Self.currentOutput())
        }
    }

    /// Linphone's audio session settings for a CallKit call (play and record, voice chat).
    /// CallKit's answer and start actions run this before CallKit activates the session.
    func prepareAudioSession() {
        do {
            try ensureCore().configureAudioSession()
        } catch {
            Log.sip.error("core unavailable: \(error.localizedDescription, privacy: .public)")
        }
    }

    // MARK: Placing the join

    static func transports(_ configured: [String]) -> [String] {
        let wanted = configured.map { $0.lowercased() }.filter { $0 == "tcp" || $0 == "udp" }
        var out: [String] = []
        for t in wanted where !out.contains(t) { out.append(t) }
        return out.isEmpty ? ["tcp", "udp"] : out
    }

    private func place(_ a: Attempt) {
        attempt = a
        do {
            let core = try startedCore(a.config)
            try useTransport(a.transport, a.config)
            let address = try Factory.Instance.createAddress(addr: "sip:\(a.ext)@\(a.config.host):\(a.config.port)")
            try address.setTransport(newValue: a.transport == "udp" ? .Udp : .Tcp)
            let params = try core.createCallParams(call: nil)
            params.videoEnabled = false
            params.mediaEncryption = .None
            params.account = account
            params.addCustomHeader(headerName: "X-Link-Call-Id", headerValue: a.callId)
            guard let placed = core.inviteAddressWithParams(addr: address, params: params) else {
                fail(a.callId, "invite refused")
                return
            }
            call = placed
            if micMuted { placed.microphoneMuted = true }
            Log.sip.info("join placed call=\(a.callId) transport=\(a.transport, privacy: .public)")
        } catch {
            fail(a.callId, "setup failed")
        }
    }

    private func onCallState(_ c: Call, _ state: Call.State) {
        guard c === call, var a = attempt else { return }
        switch state {
        case .OutgoingRinging, .OutgoingEarlyMedia:
            a.reachedServer = true
            attempt = a
            update(a.callId) { $0.state = .ringing }
        case .Connected, .StreamsRunning:
            a.reachedServer = true
            attempt = a
            let payload = c.currentParams?.usedAudioPayloadType
            let mime = payload?.mimeType
            if state == .StreamsRunning {
                if c.microphoneMuted != micMuted { c.microphoneMuted = micMuted }
                Log.sip.info("media call=\(a.callId) codec=\(mime ?? "?", privacy: .public)")
                if let payload {
                    quality.codec = payload.mimeType
                    quality.clockRate = payload.clockRate
                }
            }
            meterConnected(a.callId)
            update(a.callId) {
                $0.state = .connected
                if let mime { $0.codec = mime }
            }
            publishRoutes()
        case .Error:
            let reason = c.reason
            let transportProblem = !a.reachedServer && Self.transportReasons.contains(reason)
            let timeLeft = a.deadline.timeIntervalSinceNow > 1.5
            call = nil
            // A connected leg that failed: its report too.
            if meteredCallId != nil { finishQuality(logQuality(c), end: qualityEnd(error: true, reason: reason)) }
            if transportProblem, timeLeft, a.index + 1 < a.transports.count {
                Log.sip.notice("join over \(a.transport, privacy: .public) failed (\(String(describing: reason), privacy: .public)); trying \(a.transports[a.index + 1], privacy: .public)")
                var next = a
                next.index += 1
                place(next)
            } else {
                let code = c.errorInfo?.protocolCode ?? 0
                fail(a.callId, transportProblem || code == 0 ? String(describing: reason) : "SIP \(code)")
            }
        case .End:
            let q = logQuality(c)
            finishQuality(q, end: qualityEnd(error: false, reason: c.reason))
            if leg?.isOver == false { update(a.callId) { $0.state = .ended } }
        case .Released:
            finishQuality(quality, end: .unknown)
            call = nil
            attempt = nil
            deadline?.cancel()
            if leg?.isOver == false { update(a.callId) { $0.state = .ended } }
            stopSoon()
        default:
            break
        }
    }

    /// The call's audio statistics as Linphone last reported them, and the peaks so far.
    private func onCallStats(_ c: Call, _ stats: CallStats) {
        guard c === call, stats.type == .Audio else { return }
        quality.record(stats)
    }

    /// Logs the ended call's audio quality: the codec and numbers only. Returns them.
    @discardableResult
    private func logQuality(_ c: Call) -> CallQuality {
        var q = quality
        quality = CallQuality()
        if let stats = c.audioStats {
            var fresh = q
            fresh.record(stats)
            if fresh.hasStats { q = fresh }
        }
        q.duration = c.duration
        guard q.hasStats || !q.codec.isEmpty else { return q }
        Log.sip.info("call quality \(q.line, privacy: .public)")
        return q
    }

    // MARK: Quality report

    /// The leg connected: its meter starts on the output and the network it has now (the
    /// output only once CallKit activated the audio; until then the first one after is the start).
    private func meterConnected(_ callId: String) {
        guard !meter.connected else { return }
        meteredCallId = callId
        meter.connect(route: audioActive ? Self.currentOutput() : nil, network: network)
    }

    /// The report of the leg the meter follows, once, to the call engine (which sends it).
    private func finishQuality(_ q: CallQuality, end: QualityEnd) {
        guard let id = meteredCallId, let report = meter.finish(end, audio: q.audio) else { return }
        meteredCallId = nil
        onQuality?(id, report)
    }

    private func qualityEnd(error: Bool, reason: Reason) -> QualityEnd {
        Self.qualityEnd(
            error: error, transportReason: error ? Self.networkReasons.contains(reason) : reason == .IOError,
            networkDown: meter.networkLost, audioInterrupted: interrupted
        )
    }

    /// How a connected leg ended: the network when its connection failed (`networkReasons`) or the
    /// phone had no network then, the audio when iOS had taken it away and not given it back,
    /// normal when either side hung up, unknown for any other failure.
    static func qualityEnd(error: Bool, transportReason: Bool, networkDown: Bool, audioInterrupted: Bool) -> QualityEnd {
        // Linphone reports an RTP timeout as End with IOError and a failed connection as Error.
        if networkDown || (error && transportReason) { return .network }
        if audioInterrupted || transportReason { return .audio }
        return error ? .unknown : .normal
    }

    /// The phone's network by kind, for the report's network changes: Wi-Fi, cellular, wired,
    /// another, or none. Never which network.
    private func observeNetwork() {
        pathMonitor.pathUpdateHandler = { [weak self] path in
            let kind = Self.networkKind(path)
            MainActor.assumeIsolated { self?.networkChanged(kind) }
        }
        pathMonitor.start(queue: .main)
    }

    private func networkChanged(_ kind: NetworkKind) {
        guard kind != network else { return }
        network = kind
        if meteredCallId != nil {
            Log.sip.info("network \(kind.rawValue, privacy: .public) during the call")
            meter.network(kind)
        }
    }

    nonisolated static func networkKind(_ path: NWPath) -> NetworkKind {
        let kinds: [NWInterface.InterfaceType] = [.wifi, .cellular, .wiredEthernet]
        return networkKind(
            satisfied: path.status == .satisfied, used: kinds.filter { path.usesInterfaceType($0) },
            available: path.availableInterfaces.map(\.type)
        )
    }

    /// A satisfied path's kind by the interfaces it uses, else (through a VPN such as Tailscale,
    /// whose tunnel is "other") the first real interface the phone has.
    nonisolated static func networkKind(satisfied: Bool, used: [NWInterface.InterfaceType], available: [NWInterface.InterfaceType]) -> NetworkKind {
        guard satisfied else { return .none }
        for type in used + available {
            switch type {
            case .wifi: return .wifi
            case .cellular: return .cellular
            case .wiredEthernet: return .wired
            default: continue
            }
        }
        return .other
    }

    /// The kind of output iOS plays on now; nil for none, or one Link has no kind for.
    private static func currentOutput() -> RouteType? {
        AVAudioSession.sharedInstance().currentRoute.outputs.first.flatMap { routeType($0.portType) }
    }

    /// The join didn't reach the server in time: give up on it.
    private func deadlinePassed(_ callId: String) {
        guard let a = attempt, a.callId == callId, !a.reachedServer else { return }
        Log.sip.notice("join call=\(callId) got no answer before its deadline")
        let c = call
        call = nil
        fail(callId, "no answer in time")
        try? c?.terminate()
    }

    private func fail(_ callId: String, _ why: String) {
        Log.sip.notice("join failed call=\(callId): \(why, privacy: .public)")
        var l = leg.flatMap { $0.callId == callId ? $0 : nil } ?? SipLeg(callId: callId, state: .failed)
        l.state = .failed
        l.failure = why
        attempt = nil
        call = nil
        deadline?.cancel()
        publish(l)
        stopSoon()
    }

    private func update(_ callId: String, _ change: (inout SipLeg) -> Void) {
        var l = leg.flatMap { $0.callId == callId ? $0 : nil } ?? SipLeg(callId: callId, state: .dialing)
        change(&l)
        publish(l)
    }

    private func publish(_ new: SipLeg?) {
        guard new != leg else { return }
        leg = new
        onLegChange?(new)
    }

    // MARK: Core

    private func ensureCore() throws -> Core {
        if let core { return core }
        // liblinphone logs each join's request URI (with its one-time token) at error
        // level, so release builds keep only fatal messages.
        LoggingService.Instance.logLevel = verbose ? .Warning : .Fatal
        let c = try Factory.Instance.createCoreWithConfig(config: Self.memoryConfig(), systemContext: nil)
        c.callkitEnabled = true
        c.limeX3DhEnabled = false
        c.ipv6Enabled = false
        c.videoCaptureEnabled = false
        c.videoDisplayEnabled = false
        c.pushNotificationEnabled = false
        c.keepAliveEnabled = false
        c.useRfc2833ForDtmf = true
        c.useInfoForDtmf = false
        c.maxCalls = 1
        c.sipTransportTimeout = Self.tcpConnectTimeoutMs
        c.audioAdaptiveJittcompEnabled = true
        c.audioJittcomp = Self.jitterBufferMs
        c.setUserAgent(name: "Link-iOS", version: userAgentVersion)
        let transports = try Factory.Instance.createTransports()
        transports.udpPort = -1 // random
        transports.tcpPort = -1
        transports.tlsPort = 0
        transports.dtlsPort = 0
        try c.setTransports(newValue: transports)
        Self.configureCodecs(c)
        let delegate = CoreDelegateStub(
            onCallStateChanged: { [weak self] _, call, state, _ in
                MainActor.assumeIsolated { self?.onCallState(call, state) }
            },
            onCallStatsUpdated: { [weak self] _, call, stats in
                MainActor.assumeIsolated { self?.onCallStats(call, stats) }
            },
            onAudioDeviceChanged: { [weak self] _, _ in
                MainActor.assumeIsolated { self?.publishRoutes() }
            },
            onAudioDevicesListUpdated: { [weak self] _ in
                MainActor.assumeIsolated { self?.publishRoutes() }
            },
            onAccountRegistrationStateChanged: { [weak self] _, _, state, _ in
                MainActor.assumeIsolated { self?.onRegistration(state) }
            }
        )
        c.addDelegate(delegate: delegate)
        core = c
        coreDelegate = delegate
        return c
    }

    /// Linphone's settings in memory only, and none of its databases: Link keeps no
    /// chats, contacts or call logs in Linphone (they would hold the one-time join URIs,
    /// and the call service keeps the history).
    static func memoryConfig() throws -> Config {
        let config = try Factory.Instance.createConfig(path: nil)
        for key in ["uri", "call_logs_db_uri", "friends_db_uri", "zrtp_secrets_db_uri"] {
            config.setString(section: "storage", key: key, value: "null")
        }
        return config
    }

    /// The core, started, with the account for `config` (never registering).
    ///
    /// Linphone's stop frees every account and auth info (`sip_config_uninit`), and a start
    /// from Off reads them again from its config as new objects. A kept `account` is then no
    /// longer the core's, and a join through it goes out as the core's default identity
    /// (`sip:mobile@…`, iOS's user name) with no password for Asterisk's challenge. So the
    /// account and its auth info are made again after every start, not only for a new config.
    private func startedCore(_ config: SipConfig) throws -> Core {
        let c = try ensureCore()
        stopTimer?.cancel()
        let wasOn = c.globalState == .On
        try Self.start(c)
        if Self.needsAccount(wasOn: wasOn, kept: accountKey, wanted: config) {
            // If setup throws, the next attempt must rebuild the account too.
            accountKey = nil
            account = nil
            accountTransport = nil
            c.clearAccounts()
            c.clearAllAuthInfo()
            let auth = try Factory.Instance.createAuthInfo(username: config.username, userid: nil, passwd: config.password, ha1: nil, realm: config.realm, domain: nil)
            c.addAuthInfo(info: auth)
            let params = try c.createAccountParams()
            try params.setServeraddress(newValue: Factory.Instance.createAddress(addr: Self.serverURI(config, Self.transports(config.transports)[0])))
            try params.setIdentityaddress(newValue: Factory.Instance.createAddress(addr: Self.identity(config)))
            params.registerEnabled = false
            params.publishEnabled = false
            params.pushNotificationAllowed = false
            params.remotePushNotificationAllowed = false
            params.expires = 60
            let acc = try c.createAccount(params: params)
            try c.addAccount(account: acc)
            c.defaultAccount = acc
            account = acc
            accountKey = config
            accountTransport = Self.transports(config.transports)[0]
        }
        return c
    }

    /// The account must be made (again): for another config, or when the core was not
    /// running, since a stopped core has dropped it.
    static func needsAccount(wasOn: Bool, kept: SipConfig?, wanted: SipConfig) -> Bool {
        !wasOn || kept != wanted
    }

    /// The device's SIP identity: its own endpoint name, which Asterisk identifies it by.
    static func identity(_ config: SipConfig) -> String {
        "sip:\(config.username)@\(config.host)"
    }

    /// Starts the core and marks its packets. Linphone ignores DSCP settings until the
    /// core is on (and has no marking when they are unset), so they follow every start.
    static func start(_ c: Core) throws {
        guard c.globalState != .On else { return }
        try c.start()
        c.audioDscp = audioDscp
        c.sipDscp = sipDscp
    }

    static func serverURI(_ config: SipConfig, _ transport: String) -> String {
        "sip:\(config.host):\(config.port);transport=\(transport)"
    }

    /// An INVITE to the account's own host is routed through the account's server
    /// address, so that address carries the transport of the attempt.
    private func useTransport(_ transport: String, _ config: SipConfig) throws {
        guard transport != accountTransport, let account, let params = account.params?.clone() else { return }
        try params.setServeraddress(newValue: Factory.Instance.createAddress(addr: Self.serverURI(config, transport)))
        account.params = params
        accountTransport = transport
    }

    static func configureCodecs(_ c: Core) {
        let all = c.audioPayloadTypes
        var keep: [Int] = []
        for mime in codecs {
            if let i = all.firstIndex(where: { $0.mimeType.lowercased() == mime }) { keep.append(i) }
        }
        for (i, pt) in all.enumerated() { _ = pt.enable(enabled: keep.contains(i)) }
        if let opus = all.first(where: { $0.mimeType.lowercased() == "opus" }) {
            opus.recvFmtp = withInbandFec(opus.recvFmtp)
        }
        c.audioPayloadTypes = keep.map { all[$0] } + all.indices.filter { !keep.contains($0) }.map { all[$0] }
    }

    /// Opus's receive format parameters asking the far end for in-band FEC
    /// (`useinbandfec=1`), so a lost packet can be rebuilt from the next one. Linphone's
    /// own parameters stay; an explicit `useinbandfec=0` becomes 1.
    static func withInbandFec(_ fmtp: String?) -> String {
        var params = (fmtp ?? "").split(separator: ";").map { $0.trimmingCharacters(in: .whitespaces) }.filter { !$0.isEmpty }
        params.removeAll { $0.lowercased().hasPrefix("useinbandfec=") }
        params.append("useinbandfec=1")
        return params.joined(separator: "; ")
    }

    private func onRegistration(_ state: RegistrationState) {
        switch state {
        case .Ok: registrationDone(true)
        case .Failed: registrationDone(false)
        default: break
        }
    }

    private func registrationDone(_ ok: Bool) {
        registrationTimeout?.cancel()
        registrationTimeout = nil
        let waiting = registration
        registration = nil
        waiting?.resume(returning: ok)
    }

    private func stopSoon(after seconds: Double = 1) {
        stopTimer?.cancel()
        stopTimer = Task { @MainActor [weak self] in
            try? await Task.sleep(nanoseconds: UInt64(seconds * 1_000_000_000))
            guard !Task.isCancelled, let self, let core = self.core else { return }
            if self.call == nil, self.registration == nil, core.globalState == .On {
                core.stop()
            }
        }
    }

    // MARK: Audio routes

    /// Linphone's audio devices as the call screen's routes. On iOS the phone's own
    /// receiver is the built-in "Microphone" device, which also plays.
    static func routeType(_ device: AudioDevice) -> RouteType? {
        switch device.type {
        case .Microphone: device.hasCapability(capability: .CapabilityPlay) ? .earpiece : nil
        case .Earpiece: .earpiece
        case .Speaker: .speaker
        case .Bluetooth, .BluetoothA2DP, .HearingAid: .bluetooth
        case .Headset, .Headphones, .GenericUsb: .wired
        default: nil
        }
    }

    static func routeName(_ type: RouteType, _ device: AudioDevice) -> String {
        switch type {
        case .earpiece: "iPhone"
        case .speaker: "Speaker"
        case .bluetooth, .wired: device.deviceName.isEmpty ? (type == .wired ? "Headphones" : "Bluetooth") : device.deviceName
        }
    }

    /// The type of the route iOS is playing to right now (CallKit's own route button can
    /// change it without Linphone).
    static func routeType(_ port: AVAudioSession.Port) -> RouteType? {
        switch port {
        case .builtInReceiver: .earpiece
        case .builtInSpeaker: .speaker
        case .bluetoothHFP, .bluetoothA2DP, .bluetoothLE, .carAudio: .bluetooth
        case .headphones, .usbAudio, .lineOut: .wired
        default: nil
        }
    }

    private func publishRoutes() {
        guard let core, var l = leg, !l.isOver else { return }
        var routes: [AudioRoute] = []
        for device in core.audioDevices where device.hasCapability(capability: .CapabilityPlay) {
            guard let type = Self.routeType(device) else { continue }
            let route = AudioRoute(id: device.id, type: type, name: Self.routeName(type, device))
            if !routes.contains(where: { $0.type == route.type && $0.name == route.name }) { routes.append(route) }
        }
        l.routes = routes
        l.route = currentRoute(routes) ?? l.route
        publish(l)
    }

    private func currentRoute(_ routes: [AudioRoute]) -> AudioRoute? {
        if let output = AVAudioSession.sharedInstance().currentRoute.outputs.first, let type = Self.routeType(output.portType) {
            let ofType = routes.filter { $0.type == type }
            if let named = ofType.first(where: { $0.name == output.portName }) { return named }
            if let first = ofType.first { return first }
        }
        if let out = call?.outputAudioDevice { return routes.first { $0.id == out.id } }
        return nil
    }

    // MARK: Audio session events

    private func observeAudioSession() {
        let center = NotificationCenter.default
        let session = AVAudioSession.sharedInstance()
        observers.append(center.addObserver(forName: AVAudioSession.didBecomeInactiveNotification, object: session, queue: .main) { [weak self] note in
            let context = note.userInfo?[AVAudioSession.deactivationContextKey] as? AVAudioSession.DeactivationContext
            let bySystem = context?.source == .system
            MainActor.assumeIsolated { self?.sessionInactive(bySystem: bySystem) }
        })
        observers.append(center.addObserver(forName: AVAudioSession.resumptionRecommendationNotification, object: session, queue: .main) { [weak self] note in
            let context = note.userInfo?[AVAudioSession.resumptionContextKey] as? AVAudioSession.ResumptionContext
            let resume = context?.recommendation == .shouldResume
            MainActor.assumeIsolated { self?.resumption(resume) }
        })
        observers.append(center.addObserver(forName: AVAudioSession.routeChangeNotification, object: session, queue: .main) { [weak self] note in
            let reason = (note.userInfo?[AVAudioSessionRouteChangeReasonKey] as? UInt).flatMap(AVAudioSession.RouteChangeReason.init(rawValue:))
            MainActor.assumeIsolated { self?.routeChanged(reason) }
        })
        observers.append(center.addObserver(forName: AVAudioSession.mediaServicesWereResetNotification, object: session, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated { self?.mediaServicesReset() }
        })
    }

    /// The system took the audio away during a call (Siri, an alarm, another app's call).
    /// CallKit ends Link's call itself when the person picks a cellular call ("End &
    /// Accept"); after anything shorter the call's audio has to start again.
    private func sessionInactive(bySystem: Bool) {
        guard bySystem, call != nil, audioActive else { return }
        Log.sip.notice("audio interrupted")
        interrupted = true
    }

    private func resumption(_ resume: Bool) {
        guard interrupted, let core, call != nil, audioActive else { return }
        interrupted = false
        Log.sip.notice("audio interruption over (resume recommended: \(resume, privacy: .public))")
        // Linphone's audio unit stopped with the interruption: restart it. A call is
        // always resumed, whatever the recommendation: the other side is still talking.
        core.activateAudioSession(activated: false)
        core.activateAudioSession(activated: true)
    }

    /// A headset came or went: the call screen's routes follow.
    private func routeChanged(_ reason: AVAudioSession.RouteChangeReason?) {
        guard call != nil else { return }
        if reason == .newDeviceAvailable || reason == .oldDeviceUnavailable {
            Log.sip.info("audio devices changed")
        }
        let output = Self.currentOutput()
        Log.sip.info("audio output \(output?.rawValue ?? "other", privacy: .public) (reason \(reason?.rawValue ?? 0, privacy: .public))")
        if audioActive { meter.route(output) }
        publishRoutes()
    }

    /// The media server restarted: every audio object is gone, so Linphone reloads its
    /// sound cards and, during a call, sets the session up and restarts its audio.
    private func mediaServicesReset() {
        Log.sip.error("media services were reset")
        guard let core else { return }
        core.reloadSoundDevices()
        guard call != nil else { return }
        core.configureAudioSession()
        if audioActive {
            core.activateAudioSession(activated: false)
            core.activateAudioSession(activated: true)
        }
        publishRoutes()
    }

    // MARK: Tests

    /// The enabled codecs, in order of preference.
    func enabledCodecs() throws -> [String] {
        try ensureCore().audioPayloadTypes.filter { $0.enabled() }.map { $0.mimeType.lowercased() }
    }

    /// The core is started (tests).
    var coreRunning: Bool { core?.globalState == .On }

    /// Whether the Linphone call of the join has its microphone muted; nil without one (tests).
    var callMicrophoneMuted: Bool? { call?.microphoneMuted }

    /// Stops the core now (tests).
    func stopNow() {
        stopTimer?.cancel()
        if let c = call { try? c.terminate() }
        call = nil
        attempt = nil
        deadline?.cancel()
        if let core, core.globalState == .On { core.stop() }
    }

    /// The started core's media settings (tests).
    func mediaSettings() throws -> (audioDscp: Int, sipDscp: Int, adaptiveJitter: Bool, jitterMs: Int, opusRecvFmtp: String?) {
        let c = try ensureCore()
        try Self.start(c)
        let opus = c.audioPayloadTypes.first { $0.mimeType.lowercased() == "opus" }
        return (c.audioDscp, c.sipDscp, c.audioAdaptiveJittcompEnabled, c.audioJittcomp, opus?.recvFmtp)
    }
}

/// Linphone's stats as `CallQuality` reads them (the names are Linphone's own).
extension CallStats: LinphoneAudioStats {}
