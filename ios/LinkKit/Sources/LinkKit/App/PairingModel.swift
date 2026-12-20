import Foundation
import Observation

/// Link as found on the home Wi-Fi: where, its key and what it takes now.
public struct FoundServer: Sendable, Equatable {
    /// `https://10.42.0.66:8443/`.
    public var apiBase: String
    /// The key the server presented (SPKI pin). Everything after the probe trusts only this.
    public var pin: String
    public var mode: PairingMode

    public init(apiBase: String, pin: String, mode: PairingMode) {
        self.apiBase = apiBase
        self.pin = pin
        self.mode = mode
    }

    public var display: String { ServerAddress.display(apiBase) }
    /// First 12 characters of the server key.
    public var fingerprint: String { HomeServer.fingerprint(pin) }
}

/// How sending the PIN went (`LinkModel.joinWithPin`).
public enum PairAttempt: Sendable, Equatable {
    case enrolled
    case refused(APIError)
    /// Another key answered than the one checked: nothing was sent.
    case pinMismatch
    case unreachable
    /// The answer couldn't be used or kept; the message says why.
    case failed(String)
}

/// Connect at home looks for Link via Bonjour or a typed private address. After the person
/// compares the key, the phone can enter a PIN or, on legacy servers, create
/// it. The PIN lives in memory only while it is typed and sent: never logged, stored or shown,
/// and forgotten when Link goes to the background.
@MainActor
@Observable
public final class PairingModel {
    public enum Phase: Sendable, Equatable {
        /// Welcome: not looking.
        case idle
        case searching
        /// Nothing answered, or the person said the key differs (`error` says so).
        case notFound
        /// A Link answered that has no PIN joining (`404`): codes only.
        case older
        /// `server` is shown: compare its key first, or,
        /// `locked`, why it can't be joined yet.
        case found
        /// First phone: create a PIN, then enter it again.
        case create, confirm
        /// Join: enter Link's PIN.
        case enter
    }

    /// Seconds Bonjour is given.
    public static let browseSeconds: TimeInterval = 3
    /// Seconds each address gets to show its key, and to say its mode.
    public static let probeSeconds: TimeInterval = 3
    public static let statusSeconds: TimeInterval = 4

    public private(set) var phase: Phase = .idle
    public private(set) var server: FoundServer?
    /// Digits entered on the current PIN page (the dots).
    public private(set) var digits = 0
    /// The PIN is on its way.
    public private(set) var sending = false
    public private(set) var error: String?

    /// Connect at home's page is open (pushed over Welcome).
    public var onPairPage: Bool { phase != .idle }
    /// A PIN page is showing.
    public var onPinPage: Bool { [.create, .confirm, .enter].contains(phase) }

    @ObservationIgnored var join: @MainActor (FoundServer, PairingMode, String) async -> PairAttempt = { _, _, _ in .unreachable }
    /// Waits before Link is asked again (busy with another PIN); tests make it instant.
    @ObservationIgnored public var wait: @Sendable (TimeInterval) async -> Void = { try? await Task.sleep(nanoseconds: UInt64($0 * 1e9)) }
    @ObservationIgnored private let connector: Connector
    @ObservationIgnored private let discovery: ServerDiscovery
    @ObservationIgnored private let log: LinkLogger
    @ObservationIgnored private var entry = PinEntry()
    @ObservationIgnored private var first = PinEntry()
    /// Bumped by every new search, reset and sign-out: a late answer is dropped.
    @ObservationIgnored private var generation = 0
    @ObservationIgnored private var alternatives: [FoundServer] = []
    @ObservationIgnored private var task: Task<Void, Never>?

    public init(connector: Connector, discovery: ServerDiscovery, log: @escaping LinkLogger = { _ in }) {
        self.connector = connector
        self.discovery = discovery
        self.log = log
    }

    // MARK: Finding Link

    /// Connect at home: opens the page and looks.
    public func start() {
        guard phase == .idle else { return }
        search()
    }

    /// A manual lookup contacts exactly one address. Never search after an invalid entry.
    public func manual(_ input: String) {
        guard phase == .notFound || phase == .older else { return }
        let host = input.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let base = HomeServer.candidate(host: host, port: HomeServer.port) else {
            error = PairingText.invalidAddress
            phase = .notFound
            return
        }
        search(at: base)
    }

    public func search() { search(at: nil) }

    /// A paired phone may have set a PIN. Ask only the server shown, with the same key.
    /// Even if it now accepts PINs, the person still has to compare that key.
    public func checkAgain() {
        guard phase == .found, let server, server.mode == .locked else { return }
        search(at: server.apiBase, pinnedTo: server.pin)
    }

    private func search(at address: String?, pinnedTo previousKey: String? = nil) {
        guard !sending else { return }
        task?.cancel()
        generation += 1
        if previousKey == nil { alternatives.removeAll() }
        let gen = generation
        clearEntries()
        server = nil
        error = nil
        phase = .searching
        task = Task { @MainActor [weak self] in
            guard let self, gen == self.generation else { return }
            let bases: [String]
            if let address {
                bases = [address]
            } else {
                bases = HomeServer.candidates(await self.discovery.browse(seconds: Self.browseSeconds))
            }
            var older = false
            var problem: String?
            var candidates: [FoundServer] = []
            for base in bases {
                guard gen == self.generation else { return }
                guard let url = URL(string: base) else { continue }
                do {
                    let pin: String
                    if let previousKey {
                        pin = previousKey
                    } else {
                        pin = try await self.connector.probePin(base: url, timeout: Self.probeSeconds)
                        guard gen == self.generation else { return }
                    }
                    let status = try await self.connector.api(base: url, pin: pin) { nil }.pairing(timeout: Self.statusSeconds)
                    guard let mode = status.modeValue else { continue }
                    let candidate = FoundServer(apiBase: base, pin: pin, mode: mode)
                    if !candidates.contains(where: { $0.pin == pin }) { candidates.append(candidate) }
                } catch let e as APIError where e.httpStatus == 403 && e.code == "home_lan_only" {
                    problem = PairingText.homeOnly
                } catch let e as APIError where e.httpStatus == 404 {
                    older = true
                } catch TransportError.pinMismatch where previousKey != nil {
                    problem = PairingText.pinMismatch
                } catch {
                    continue
                }
            }
            guard gen == self.generation else { return }
            if let first = candidates.first {
                self.server = first
                if previousKey == nil { self.alternatives = Array(candidates.dropFirst()) }
                self.phase = .found
                return
            }
            self.alternatives.removeAll()
            self.phase = older && problem == nil ? .older : .notFound
            self.error = problem ?? (address != nil && !older ? PairingText.unreachable : nil)
            self.log("link not found on the home network\(older ? " (older server)" : "")")
        }
    }

    // MARK: Connect

    /// Only after the person compared the key.
    public func connect() {
        guard phase == .found, let s = server, s.mode != .locked, !sending else { return }
        error = nil
        phase = pinPhase(s.mode)
    }

    /// No PIN has been sent. Offer another server if there is one.
    public func keyDiffers() {
        guard phase == .found, server != nil else { return }
        log("key of the server on the home network refused")
        server = alternatives.isEmpty ? nil : alternatives.removeFirst()
        error = PairingText.notYours
        phase = server == nil ? .notFound : .found
    }

    /// Back to Welcome; what was entered is forgotten and a search on its way is dropped.
    public func back() {
        guard !sending else { return }
        reset()
    }

    // MARK: The PIN

    public func type(_ c: Character) {
        guard !sending, onPinPage, entry.type(c) else { return }
        error = nil
        digits = entry.count
        guard entry.isComplete else { return }
        switch phase {
        case .create:
            first = entry
            entry.clear()
            digits = 0
            phase = .confirm
        case .confirm:
            if entry == first {
                send(.setup, entry.value)
            } else {
                clearEntries()
                error = PairingText.noMatch
                phase = .create
            }
        case .enter:
            send(.join, entry.value)
        default:
            break
        }
    }

    public func deleteDigit() {
        guard !sending, onPinPage else { return }
        entry.delete()
        digits = entry.count
    }

    private func pinPhase(_ mode: PairingMode) -> Phase { mode == .setup ? .create : .enter }

    private func send(_ mode: PairingMode, _ pin: String) {
        guard let s = server else { return }
        sending = true
        let gen = generation
        task = Task { @MainActor [weak self] in
            guard let self else { return }
            var result = await self.join(s, mode, pin)
            // Busy with another PIN: Link asks for a second's wait; once.
            if case .refused(let e) = result, PairingText.isBusy(e) {
                await self.wait(1)
                guard gen == self.generation else { return }
                result = await self.join(s, mode, pin)
            }
            guard gen == self.generation else { return }
            self.clearEntries()
            switch result {
            case .enrolled:
                self.alternatives.removeAll()
                self.server = nil
                self.error = nil
                self.phase = .idle
            case .refused(let e):
                await self.refused(e, mode: mode, server: s, gen: gen)
            case .pinMismatch:
                self.server = nil
                self.error = PairingText.pinMismatch
                self.phase = .notFound
            case .unreachable:
                self.error = PairingText.unreachable
                self.phase = self.pinPhase(mode)
            case .failed(let message):
                self.error = message
                self.phase = self.pinPhase(mode)
            }
            if gen == self.generation { self.sending = false }
        }
    }

    private func refused(_ e: APIError, mode: PairingMode, server s: FoundServer, gen: Int) async {
        log("pin refused mode=\(mode.rawValue) status=\(e.httpStatus) code=\(e.code)")
        switch e.code {
        case "home_lan_only", "device_limit_reached":
            error = PairingText.problem(e)
            phase = .found
            return
        default:
            break
        }
        guard e.httpStatus == 403, let url = URL(string: s.apiBase) else {
            error = PairingText.problem(e)
            phase = pinPhase(mode)
            return
        }
        // A wrong PIN, or Link's mode changed meanwhile (another phone set it up): ask again.
        let now = try? await connector.api(base: url, pin: s.pin) { nil }.pairing(timeout: Self.statusSeconds).modeValue
        guard gen == generation else { return }
        guard let now, now != mode else {
            error = mode == .join ? PairingText.wrongPin : PairingText.refused(e.code)
            phase = pinPhase(mode)
            return
        }
        server?.mode = now
        switch now {
        case .join:
            error = PairingText.setUpMeanwhile
            phase = .enter
        case .setup:
            error = PairingText.noPinNow
            phase = .create
        case .locked:
            error = nil
            phase = .found
        }
    }

    // MARK: Lifecycle

    /// Link went to the background: what was entered is forgotten (a first PIN too).
    public func backgrounded() {
        guard !sending else { return }
        clearEntries()
        if phase == .confirm { phase = .create }
    }

    /// Link came back in front: look again when nothing was found (the Wi-Fi may have changed).
    public func foregrounded() {
        if phase == .notFound, error == nil { search() }
    }

    /// Back to Welcome (sign-out, enrollment another way, Back).
    public func reset() {
        task?.cancel()
        task = nil
        generation += 1
        alternatives.removeAll()
        clearEntries()
        sending = false
        server = nil
        error = nil
        phase = .idle
    }

    private func clearEntries() {
        entry.clear()
        first.clear()
        digits = 0
    }

    /// Waits for the search or the PIN on its way (tests).
    public func settle() async {
        for _ in 0..<50 {
            for _ in 0..<10 { await Task.yield() }
            guard let t = task else { return }
            await t.value
            if !(sending || phase == .searching) { return }
        }
    }
}
