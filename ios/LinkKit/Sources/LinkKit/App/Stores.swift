import Foundation

/// What enrollment leaves on the phone. The app keeps it as one Keychain item
/// (`kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`: a locked phone can still answer and
/// open the caller in a push, it never leaves the phone, and it isn't in backups).
public struct Credentials: Codable, Sendable, Equatable, CustomStringConvertible {
    public var apiBase: String
    public var pin: String
    public var deviceId: String
    public var deviceName: String
    public var enrolledAt: String
    public var apiToken: String
    public var sipUsername: String
    public var sipPassword: String
    public var sipRealm: String
    public var sipPort: Int
    public var sipTransports: [String]
    /// The push key (contract 5.1): opens the caller's number in a VoIP push. Nil for a
    /// phone enrolled before push keys existed, until it has asked for one.
    public var pushKey: String?
    /// The server's address before the last switch in Settings › Server address (the same
    /// server, its home network or Tailscale address), offered to switch back. Nil until the
    /// first switch; absent from what older versions saved.
    public var previousApiBase: String?
    /// The server's addresses as it last listed them (`server_addresses`, contract 3.1), in the
    /// app's form (`ServerAddress.learned`). Nil from a server that lists none, and absent from
    /// what older versions saved.
    public var serverAddresses: [String]?

    public init(
        apiBase: String, pin: String, deviceId: String, deviceName: String, enrolledAt: String, apiToken: String,
        sipUsername: String, sipPassword: String, sipRealm: String, sipPort: Int, sipTransports: [String],
        pushKey: String? = nil, previousApiBase: String? = nil, serverAddresses: [String]? = nil
    ) {
        self.apiBase = apiBase
        self.pin = pin
        self.deviceId = deviceId
        self.deviceName = deviceName
        self.enrolledAt = enrolledAt
        self.apiToken = apiToken
        self.sipUsername = sipUsername
        self.sipPassword = sipPassword
        self.sipRealm = sipRealm
        self.sipPort = sipPort
        self.sipTransports = sipTransports
        self.pushKey = pushKey
        self.previousApiBase = previousApiBase
        self.serverAddresses = serverAddresses
    }

    /// Every address of the server this phone knows, the one in use first
    /// (`ServerAddress.known`): the server's list and the address before the last switch.
    public var knownApiBases: [String] {
        ServerAddress.known(inUse: apiBase, server: serverAddresses ?? [], previous: previousApiBase)
    }

    /// Never prints the token, the password or the push key.
    public var description: String { "Credentials(device \(deviceId) at \(EnrollLink.host(of: apiBase)))" }

    public var host: String { EnrollLink.host(of: apiBase) }

    public var sipConfig: SipConfig {
        SipConfig(host: host, port: sipPort, username: sipUsername, password: sipPassword, realm: sipRealm, transports: sipTransports)
    }
}

public enum CredentialStoreError: Error, Sendable, Equatable {
    /// Before the first unlock after a restart the Keychain can't be read.
    case locked
    case failed(Int32)
}

/// The Keychain in the app, memory in tests.
public protocol CredentialStore: Sendable {
    func load() throws -> Credentials?
    func save(_ credentials: Credentials) throws
    func clear()
}

/// Small, non-secret local state (UserDefaults in the app).
@MainActor
public protocol LocalState: AnyObject, Sendable {
    /// Missed calls that ended after this are unseen.
    var recentsSeenUpTo: Date? { get set }
    var lastSipCheckAt: Date? { get set }
    /// True once the person has gone through the Permissions step.
    var onboarded: Bool { get set }
    /// Set when the server signed this phone out (401), so the app can say so once.
    var signedOutByServer: Bool { get set }
    var dedupe: [String: Date] { get set }
    /// Per conversation (`peer`): when it was last open on this phone. Received messages
    /// after it are unread.
    var smsReadUpTo: [String: Date] { get set }
    /// The newest message of this phone's first SMS load: older messages are never unread.
    var smsBaseline: Date? { get set }
    /// A VoIP push's caller didn't open with this phone's push key: a new key is asked for
    /// at the next refresh. Kept because the push may have launched Link in the background,
    /// which iOS ends before any refresh.
    var pushKeyStale: Bool { get set }
    /// Settings › Assistant › Decline sends to the assistant was turned off on this phone (it is
    /// on by default).
    var declineToAssistantOff: Bool { get set }
    /// Link last said it can run the assistant (`receptionist.available`): known when a push
    /// launches Link in the background, before the settings are read again.
    var assistantAvailable: Bool { get set }
    /// Link's `GET /v1/whatsapp/status` last answered `200`: the push registration asks for
    /// WhatsApp alerts (an older server would refuse the field).
    var whatsappSeen: Bool { get set }
    /// The last registration that reached Link asked for WhatsApp alerts (Link doesn't echo it).
    var whatsappAlertsSent: Bool { get set }
    /// Settings › WhatsApp › Reply suggestions is on for this phone: the open chat's recent
    /// texts go to OpenAI through Link. Off by default; cleared at sign-out.
    var whatsappSmartReplies: Bool { get set }
    /// Reply suggestions were on while they went to Google Gemini: they are off until the
    /// person agrees to OpenAI, and Settings says why. Any change of the switch ends it.
    var whatsappRepliesAskAgain: Bool { get }
    /// Everything but `signedOutByServer`, which survives to explain the sign-out.
    func clearAccountState()
}

/// Up to 200 history entries in app-private storage, excluded from backups: shown at
/// once, and offline.
public protocol RecentsStore: Sendable {
    func load() -> HistoryResponse?
    func save(_ history: HistoryResponse)
    func clear()
}

/// The APNs alert token (texts and line alerts) as this phone knows it. iOS gives it some
/// time after `registerForRemoteNotifications`, at every launch; a push registration
/// replaces the previous one, so what it carries meanwhile matters (`sent`).
public enum AlertTokenState: Sendable, Equatable {
    /// iOS hasn't answered since launch (or since it was asked again). `last` is the token
    /// it gave before, kept on the phone (it isn't a secret).
    case pending(last: String?)
    /// Notifications aren't allowed: no alert token.
    case off
    /// The token iOS gave since launch.
    case token(String)

    /// What a registration carries: the token, the last known one while a fresh one is on
    /// its way, nothing only when notifications are off (the server then unregisters it).
    public var sent: String? {
        switch self {
        case .pending(let last): last
        case .off: nil
        case .token(let token): token
        }
    }
}

/// The PushKit VoIP token, and the APNs token for alert pushes.
@MainActor
public protocol VoIPTokens: AnyObject, Sendable {
    /// Hex token, once PushKit has one.
    var token: String? { get }
    /// The hex APNs device token for alert pushes (SMS and line alerts).
    var alert: AlertTokenState { get }
    var environment: APNsEnvironment { get }
    /// Called when PushKit gives a new VoIP token (or invalidates it: nil), and when the
    /// alert token arrives or goes (with the current VoIP token).
    var onChange: (@MainActor (String?) -> Void)? { get set }
    /// Stops VoIP pushes and alert pushes to this install (sign-out).
    func unregister()
    /// Starts them again (enrollment), asking iOS for the alert token.
    func register()
    /// Asks iOS for the alert token again (the server dropped the one it had: APNs refused
    /// it). The answer comes through `onChange`, even when it is the same token.
    func renewAlertToken()
}

extension VoIPTokens {
    public var alert: AlertTokenState { .off }
    public func renewAlertToken() {}
}

/// Makes API clients for a server: pinned for enrolled use, and a probe that reads the
/// server's pin without trusting it (manual enrollment).
public protocol Connector: Sendable {
    func api(base: URL, pin: String, token: @escaping @Sendable () -> String?) -> LinkAPI
    /// Connects, reads the server key's pin and closes without sending a request.
    func probePin(base: URL) async throws -> String
    /// `probePin` that gives up after `timeout` seconds (looking for Link on the home Wi-Fi).
    func probePin(base: URL, timeout: TimeInterval) async throws -> String
}

extension Connector {
    public func probePin(base: URL, timeout: TimeInterval) async throws -> String { try await probePin(base: base) }
}

/// Finds Link on the home Wi-Fi with Bonjour (`_link-phone._tcp`): the answers' addresses and
/// ports, as the network gave them. Nothing is trusted from them: `HomeServer.candidates`
/// keeps literal home LAN addresses on port 8443 only, and the server's key is checked next.
public protocol ServerDiscovery: Sendable {
    /// Browses for `seconds` (less when it has answers and nothing new came for a while).
    func browse(seconds: TimeInterval) async -> [DiscoveredService]
}

/// No Bonjour (tests, previews). The person can enter the address manually.
public struct NoDiscovery: ServerDiscovery {
    public init() {}
    public func browse(seconds: TimeInterval) async -> [DiscoveredService] { [] }
}

/// In-memory stores for tests and previews.
public final class MemoryCredentialStore: CredentialStore, @unchecked Sendable {
    private let lock = NSLock()
    private var value: Credentials?
    public var locked = false
    /// Saving fails (a Keychain error) and keeps what was there (tests).
    public var saveFails = false

    public init(_ value: Credentials? = nil) { self.value = value }

    public func load() throws -> Credentials? {
        lock.lock(); defer { lock.unlock() }
        if locked { throw CredentialStoreError.locked }
        return value
    }

    public func save(_ credentials: Credentials) throws {
        lock.lock(); defer { lock.unlock() }
        if saveFails { throw CredentialStoreError.failed(-25300) }
        value = credentials
    }

    public func clear() {
        lock.lock(); defer { lock.unlock() }
        value = nil
    }
}

@MainActor
public final class MemoryLocalState: LocalState {
    public var recentsSeenUpTo: Date?
    public var lastSipCheckAt: Date?
    public var onboarded = false
    public var signedOutByServer = false
    public var dedupe: [String: Date] = [:]
    public var smsReadUpTo: [String: Date] = [:]
    public var smsBaseline: Date?
    public var pushKeyStale = false
    public var declineToAssistantOff = false
    public var assistantAvailable = false
    public var whatsappSeen = false
    public var whatsappAlertsSent = false
    public var whatsappSmartReplies = false { didSet { whatsappRepliesAskAgain = false } }
    public var whatsappRepliesAskAgain = false

    public init() {}

    public func clearAccountState() {
        recentsSeenUpTo = nil
        lastSipCheckAt = nil
        onboarded = false
        dedupe = [:]
        smsReadUpTo = [:]
        smsBaseline = nil
        pushKeyStale = false
        declineToAssistantOff = false
        assistantAvailable = false
        whatsappSeen = false
        whatsappAlertsSent = false
        whatsappSmartReplies = false
        whatsappRepliesAskAgain = false
    }
}

public final class MemoryRecentsStore: RecentsStore, @unchecked Sendable {
    private let lock = NSLock()
    private var value: HistoryResponse?

    public init(_ value: HistoryResponse? = nil) { self.value = value }

    public func load() -> HistoryResponse? {
        lock.lock(); defer { lock.unlock() }
        return value
    }

    public func save(_ history: HistoryResponse) {
        lock.lock(); defer { lock.unlock() }
        value = HistoryResponse(entries: Array(history.entries.prefix(RecentsLimits.cached)))
    }

    public func clear() {
        lock.lock(); defer { lock.unlock() }
        value = nil
    }
}

public enum RecentsLimits {
    public static let cached = 200
}

/// The favourites as the server last gave them (numbers and version) in app-private
/// storage, excluded from backups: they call offline. Erased at sign-out.
public protocol FavouritesStore: Sendable {
    func load() -> FavouritesResponse?
    func save(_ favourites: FavouritesResponse)
    func clear()
}

public final class MemoryFavouritesStore: FavouritesStore, @unchecked Sendable {
    private let lock = NSLock()
    private var value: FavouritesResponse?

    public init(_ value: FavouritesResponse? = nil) { self.value = value }

    public func load() -> FavouritesResponse? {
        lock.lock(); defer { lock.unlock() }
        return value
    }

    public func save(_ favourites: FavouritesResponse) {
        lock.lock(); defer { lock.unlock() }
        value = favourites
    }

    public func clear() {
        lock.lock(); defer { lock.unlock() }
        value = nil
    }
}
