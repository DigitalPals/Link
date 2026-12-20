import Foundation
import Observation

/// The keypad's status chip and the Settings rows.
public struct LineState: Sendable, Equatable {
    public var reachable: Bool?
    public var device: DeviceView?
    public var disabled = false
    public var pinMismatch = false
    public var sipCheckedAt: Date?
    public var sipOk: Bool?
    public var checking = false

    public init(reachable: Bool? = nil, device: DeviceView? = nil, disabled: Bool = false, pinMismatch: Bool = false, sipCheckedAt: Date? = nil, sipOk: Bool? = nil, checking: Bool = false) {
        self.reachable = reachable
        self.device = device
        self.disabled = disabled
        self.pinMismatch = pinMismatch
        self.sipCheckedAt = sipCheckedAt
        self.sipOk = sipOk
        self.checking = checking
    }

    public var status: LineStatus { LineStatus.of(reachable: reachable, pushRegistered: device?.push.registered, disabled: disabled, pinMismatch: pinMismatch) }
}

public struct RecentsState: Sendable, Equatable {
    public var entries: [HistoryEntry] = []
    public var loaded = false
    public var refreshing = false
    public var offline = false
    public var seenUpTo: Date?

    public init(entries: [HistoryEntry] = [], loaded: Bool = false, refreshing: Bool = false, offline: Bool = false, seenUpTo: Date? = nil) {
        self.entries = entries
        self.loaded = loaded
        self.refreshing = refreshing
        self.offline = offline
        self.seenUpTo = seenUpTo
    }

    public var unseenMissed: Int { RecentsRules.unseenCount(entries, seenUpTo: seenUpTo) }
}

/// Welcome's pages: Enter code by hand, or joining with a PIN (`PairingModel`).
public enum EnrollPage: Sendable, Equatable, Hashable { case welcome, enterCode, pair }

public struct EnterCodeState: Sendable, Equatable {
    public var address = ""
    public var code = ""
    public var busy = false
    /// The server's pin, first 12 characters in groups of four, once connected.
    public var pinPrefix: String?
    public var error: String?

    public init(address: String = "", code: String = "", busy: Bool = false, pinPrefix: String? = nil, error: String? = nil) {
        self.address = address
        self.code = code
        self.busy = busy
        self.pinPrefix = pinPrefix
        self.error = error
    }
}

/// An external `link://enroll` link waiting for confirmation before contacting the server.
public struct PendingEnrollLink: Sendable, Equatable {
    public var target: EnrollTarget
    public var host: String
    public var pinPrefix: String

    public init(target: EnrollTarget, host: String, pinPrefix: String) {
        self.target = target
        self.host = host
        self.pinPrefix = pinPrefix
    }
}

/// Settings › Server address: switching the enrolled server to another of its addresses
/// (home network or Tailscale). Type the address, Link checks the server's key there,
/// the person confirms, Link checks this phone's account there and saves it.
public struct AddressChangeState: Sendable, Equatable {
    public enum Step: Sendable, Equatable { case edit, checking, confirm, saving }

    public var step: Step
    public var input: String
    public var error: String?
    /// The checked address as `https://host:port/` (confirm and saving).
    public var candidate: String?
    /// The checked address as people read it ("100.101.102.103").
    public var display: String?
    public var kind: ServerAddress.Kind?
    /// The enrolled pin's first 12 characters in groups of four, which the server at the
    /// new address presented.
    public var pinPrefix: String?
    /// The address before the last switch, as people read it: offered to switch back.
    public var previous: String?

    public init(
        step: Step = .edit, input: String = "", error: String? = nil, candidate: String? = nil, display: String? = nil,
        kind: ServerAddress.Kind? = nil, pinPrefix: String? = nil, previous: String? = nil
    ) {
        self.step = step
        self.input = input
        self.error = error
        self.candidate = candidate
        self.display = display
        self.kind = kind
        self.pinPrefix = pinPrefix
        self.previous = previous
    }

    /// A check or the switch is on its way.
    public var busy: Bool { step == .checking || step == .saving }
}

/// Dialogs over the home screens.
public enum HomeDialog: Sendable, Equatable {
    case signOut(busy: Bool)
    case offline(deviceId: String)
    case licences
}

public enum SignOutResult: Sendable, Equatable {
    case done
    case offline(deviceId: String)
}

/// Where a tapped notification takes the screens (`LinkModel.route`).
public enum AppRoute: Sendable, Equatable {
    /// Messages; the conversation when the message is known.
    case messages(peer: String?)
    /// Settings, where the line's state is.
    case settings
    case linkAI
    /// A call's detail: the assistant's message and the transcript (`assistant.message`).
    case call(callId: String)
    /// The call the assistant has: what is said, and Pick up (`assistant.answered`).
    case assistantCall(callId: String)
    /// Messages' WhatsApp lane; the chat when it is known (`whatsapp.received`).
    case whatsapp(chatId: String?)
}

/// The enrolled phone and every screen's state: enrollment, the line, recents,
/// sign-out, and the call engine. The SwiftUI views only read this and call its
/// methods; everything here is tested without iOS (LinkKitTests).
@MainActor
@Observable
public final class LinkModel {
    public static let pinMismatch = "This isn't your Link server."
    public static let badCode = "Check the code: it has 12 letters and digits, like 7KQ4-MZ2X-9TPH."
    public static let unreachable = "Can't reach the Link server. At home on Wi-Fi, or Tailscale on?"
    static let incompleteAnswer = "The server's answer was incomplete. Try a new code."

    // MARK: State

    public private(set) var credentials: Credentials?
    /// The Keychain couldn't be read yet (restarted, not unlocked since).
    public private(set) var credentialsLocked = false
    public private(set) var line = LineState()
    public private(set) var recents = RecentsState()
    public private(set) var signedOutByServer = false
    public private(set) var onboarded = false

    public private(set) var page: EnrollPage = .welcome
    public var enterCode = EnterCodeState()
    public private(set) var welcomeBusy = false
    public private(set) var welcomeError: String?
    public private(set) var pendingEnrollLink: PendingEnrollLink?
    public var dialog: HomeDialog?
    public private(set) var checking = false
    /// Settings › Server address while it is open; nil when closed.
    public private(set) var addressChange: AddressChangeState?

    /// The number on the keypad (a recent's call-back fills it on the unfolded screen).
    public var keypadNumber = ""
    public private(set) var keypadError: String?

    /// The phone's own contacts by number (memory only; empty without access).
    public private(set) var contactNames = ContactNames()
    /// The contacts index has been built with access (it may be empty); false while it is
    /// still being read, and without access.
    public private(set) var contactsIndexed = false
    /// A tapped notification's destination, until the screens have gone there.
    public private(set) var route: AppRoute?

    /// The call the assistant has now (contract 4.16, state `assistant`), as the event stream
    /// last showed it; nil when none. Only the view's number: never the screening.
    public static let assistantCallShown: TimeInterval = 6 * 60
    private var assistantView: (view: CallView, seenAt: Date)?
    /// The last call the bar went for, at the version that took it away: an older view of it
    /// (a poll still in flight when the put-through started) never brings the bar back.
    private var assistantGone: (callId: String, version: Int64)?

    /// "The assistant is answering · Anna de Vries" where calls are shown, while the assistant
    /// has a call; nil when it has none, and 6 minutes after the last news of it (the
    /// assistant's limit is 5), so a call whose end this phone missed doesn't stay.
    public var assistantCall: AssistantCallUi? {
        guard let shown = assistantView, now().timeIntervalSince(shown.seenAt) < Self.assistantCallShown else { return nil }
        let v = shown.view
        return AssistantCallUi(v, contact: contactNames.match(v.remote.shownNumber))
    }

    /// Settings › Assistant › Decline sends to the assistant: this phone's own choice, on by
    /// default (contract 4.16; CallKit's screen has no room for another button).
    public private(set) var declineToAssistant = true

    /// Link can run the assistant (`receptionist.available`), as it last said; kept on the phone
    /// so a call a push launched Link for knows it before the settings are read again.
    public var assistantAvailable: Bool {
        if settings.notFound { return false }
        if let r = settings.settings { return r.receptionist?.available == true }
        return local.assistantAvailable
    }

    /// Decline sends the first ring to the assistant now.
    public var declineSendsToAssistant: Bool { enrolled && assistantAvailable && declineToAssistant }

    /// The dialer's Transcribe choice for the next call from the keypad; nil follows Link's
    /// setting. Back to nil once that call is placed.
    public private(set) var keypadTranscribe: Bool?

    /// Link has the hand-off (contract 4.14 and 4.16), as its settings last said: it takes a
    /// Transcribe choice per call and hands calls over. An older Link may send `transcripts` all
    /// the same, but answers `PUT …/transcribe` with `404`.
    public var handoff: Bool { !settings.notFound && settings.settings?.handoff == true }

    /// The keypad's Transcribe switch: shown while Link has transcripts (contract 4.14) and takes
    /// a choice per call (`handoff`), on by Link's setting unless changed here.
    public var keypadTranscribeShown: Bool? {
        guard handoff, let t = settings.transcripts else { return nil }
        return keypadTranscribe ?? t.enabled
    }

    public let engine: CallEngine
    /// The shared SMS inbox (docs/sms.md section 5).
    public let sms: SMSModel
    /// The shared favourites (contract 4.8).
    public let favourites: FavouritesModel
    /// Status and the Pixel's signal bars (contract 4.11).
    public let status: StatusModel
    /// The shared settings: quiet hours, the Pixel's battery care and transcripts
    /// (docs/server-settings.md).
    public let settings: SettingsModel
    /// The open call's transcript (contract 4.14), in memory only.
    public let transcript: TranscriptModel
    /// the owner's spellings for transcripts (`/v1/vocabulary`), in memory only.
    public let vocabulary: VocabularyModel
    /// Recents' search of what was said (`POST /v1/history/search`), in memory only.
    public let conversationSearch: ConversationSearchModel
    /// Settings › Link AI's status: this month's OpenAI use (`GET /v1/ai/status`).
    public let aiStatus: AIStatusModel
    /// The call the assistant has, while its view is open: what is said, live (contract 4.16).
    public let live: AssistantLiveModel
    /// Settings › Phones: the enrolled phones, behind the phone's own check (contract 4.13).
    public let phones: PhonesModel
    /// Settings › Gateway › This Pixel: the paired Pixel's managed settings (contract 4.10).
    public let pixel: PixelModel
    /// Joining with a PIN on the home Wi-Fi, before this phone is enrolled.
    public let pairing: PairingModel
    /// WhatsApp on Link (contract 4.20), apart from SMS.
    public let whatsapp: WhatsAppModel
    /// Calls and texts deleted on this phone: hidden, and sent again until the server has them.
    public let deletions: DeleteBook

    // MARK: Ports

    @ObservationIgnored private let store: CredentialStore
    @ObservationIgnored private let local: LocalState
    @ObservationIgnored private let cache: RecentsStore
    @ObservationIgnored private let tokens: VoIPTokens
    @ObservationIgnored private let connector: Connector
    @ObservationIgnored private let sip: SipEngine
    @ObservationIgnored private let contacts: ContactDirectory
    @ObservationIgnored private let notices: CallNotices
    @ObservationIgnored private let appVersion: String
    @ObservationIgnored private let deviceName: @MainActor () -> String
    @ObservationIgnored private let now: @MainActor () -> Date
    @ObservationIgnored private let log: LinkLogger
    @ObservationIgnored private var isForeground = false
    @ObservationIgnored private var cachedAPI: (Credentials, LinkAPI)?
    @ObservationIgnored private var probed: (apiBase: String, pin: String)?
    @ObservationIgnored private var refreshTask: Task<Void, Never>?
    @ObservationIgnored private var tasks: [UUID: Task<Void, Never>] = [:]
    /// The push key was asked for since the last refresh that found it working: a server
    /// that refuses isn't asked again until the next launch.
    @ObservationIgnored private var pushKeyAsked = false
    /// iOS was asked for the alert token again since the server last had one
    /// (`checkAlertToken`).
    @ObservationIgnored private var alertRenewed = false
    /// The push registration on its way (`sendPushToken`), one at a time.
    @ObservationIgnored private var registering: Task<DeviceView?, Never>?
    /// The tokens changed while `registering` was on its way: it sends once more.
    @ObservationIgnored private var registerAgain = false
    /// The call deletes on their way (`sendCallDeletes`), one run at a time.
    @ObservationIgnored private var deletingCalls: Task<Void, Never>?
    @ObservationIgnored private var deleteCallsAgain = false
    /// How long an alert push for an open conversation waits for its message before the
    /// banner shows anyway.
    @ObservationIgnored var bannerWait: TimeInterval = 2
    /// The recents cache has a file (so an unchanged list isn't written again), known
    /// without reading and decoding the file.
    @ObservationIgnored private var recentsCached = false
    /// Recents reads started, the newest one shown, and how many are on their way.
    @ObservationIgnored private var recentsReads = 0
    @ObservationIgnored private var recentsShown = 0
    @ObservationIgnored private var recentsReading = 0
    /// The event stream connected while a call was being set up: its reload of the inbox
    /// and the favourites waits until the call connects or ends.
    @ObservationIgnored private(set) var streamReloadDeferred = false
    /// `recentNumbers` for the recents and the SMS revision it was worked out from.
    @ObservationIgnored private var recentNumbersCache: (entries: [HistoryEntry], sms: UInt64, value: [RecentNumber])?
    @ObservationIgnored private var recentsSectionsCache: (key: RecentsSectionsKey, value: [RecentsSection])?
    /// Bumped when the address sheet closes or its input changes: a check or switch on its
    /// way for an older one is ignored when it answers.
    @ObservationIgnored private var addressGeneration = 0
    @ObservationIgnored private var addressTask: Task<Void, Never>?
    /// A known server address is on a Wi-Fi or wired IPv4 subnet of this phone
    /// (`ServerAddress.onHomeNetwork`). Home network addresses
    /// are tried first then, Tailscale ones otherwise (contract 3.1).
    @ObservationIgnored public var onHomeNetwork: @MainActor ([String]) -> Bool = { _ in false }
    @ObservationIgnored private let clock: EngineClock
    /// The choice of address on its way (`chooseServer`), one at a time.
    @ObservationIgnored private var choosing: Task<Bool, Never>?
    /// The network changed while `choosing` was on its way: it checks once more after it.
    @ObservationIgnored private var chooseAgain = false
    /// A trigger that may move a ringing call's server joined `choosing` (`CallEngine.serverMayMove`).
    @ObservationIgnored private var ringMoveAllowed = false
    /// A choice was asked for during a call: made when the call ends.
    @ObservationIgnored private var chooseAfterCall = false
    @ObservationIgnored private var lastChoiceAt: Date?
    @ObservationIgnored private var networkTimer: EngineTimer?

    /// What Recents' sections come from (the calls by their array: unchanged, it compares at once).
    private struct RecentsSectionsKey: Equatable {
        var entries: [HistoryEntry]
        var selfDeviceId: String?
        var seenUpTo: Date?
        var day: CalendarKey
        var missedOnly: Bool
        var names: UInt64
        var query: String
    }

    public init(
        store: CredentialStore,
        local: LocalState,
        cache: RecentsStore,
        tokens: VoIPTokens,
        connector: Connector,
        sip: SipEngine,
        system: CallSystem,
        notices: CallNotices,
        clock: EngineClock,
        contacts: ContactDirectory? = nil,
        favouritesStore: FavouritesStore? = nil,
        deletedStore: DeletedStore? = nil,
        whatsappOutbox: WhatsAppOutbox? = nil,
        discovery: ServerDiscovery? = nil,
        appVersion: String,
        deviceName: @escaping @MainActor () -> String,
        log: @escaping LinkLogger = { _ in }
    ) {
        self.store = store
        self.local = local
        self.cache = cache
        self.tokens = tokens
        self.connector = connector
        self.sip = sip
        self.contacts = contacts ?? NoContacts()
        self.notices = notices
        self.appVersion = appVersion
        self.deviceName = deviceName
        self.now = { clock.now }
        self.clock = clock
        self.log = log
        var dedupe = PushDedupe()
        dedupe.restore(local.dedupe, now: clock.now)
        engine = CallEngine(
            backend: { nil },
            sip: sip,
            system: system,
            notices: notices,
            clock: clock,
            dedupe: dedupe,
            saveDedupe: { [weak local] in local?.dedupe = $0 },
            log: log
        )
        let deletions = DeleteBook(store: deletedStore ?? MemoryDeletedStore())
        self.deletions = deletions
        sms = SMSModel(local: local, now: { clock.now }, deletions: deletions, log: log)
        favourites = FavouritesModel(store: favouritesStore ?? MemoryFavouritesStore(), log: log)
        status = StatusModel(clock: clock)
        settings = SettingsModel(clock: clock, log: log)
        phones = PhonesModel(log: log, now: { clock.now })
        pixel = PixelModel(clock: clock, log: log)
        transcript = TranscriptModel(log: log)
        vocabulary = VocabularyModel(log: log)
        conversationSearch = ConversationSearchModel(clock: clock, log: log)
        aiStatus = AIStatusModel(log: log)
        live = AssistantLiveModel(clock: clock, log: log)
        pairing = PairingModel(connector: connector, discovery: discovery ?? NoDiscovery(), log: log)
        whatsapp = WhatsAppModel(outbox: whatsappOutbox ?? MemoryWhatsAppOutbox(), now: { clock.now }, log: log)
        engine.backend = { [weak self] in self?.backend() }
        engine.declineSendsToAssistant = { [weak self] in self?.declineSendsToAssistant ?? false }
        engine.givenNameFor = { [weak self] number in await self?.givenName(for: number) }
        declineToAssistant = !local.declineToAssistantOff
        engine.pushKey = { [weak self] in self?.credentials?.pushKey }
        engine.serverUnreachable = { [weak self] in _ = await self?.chooseServer(.answer) }
        engine.contactFor = { [weak self] number in self?.contact(for: number) }
        engine.contactLookup = { [weak self] number in await self?.lookUpContact(number) }
        contactNames = self.contacts.names
        contactsIndexed = self.contacts.indexed
        self.contacts.onChange = { [weak self] names in
            guard let self else { return }
            self.contactNames = self.enrolled ? names : .none
            self.contactsIndexed = self.enrolled && self.contacts.indexed
            self.engine.contactsChanged()
        }
        sms.api = { [weak self] in self?.api() }
        sms.selfDeviceId = { [weak self] in self?.credentials?.deviceId }
        sms.onUnauthorized = { [weak self] in self?.unauthorized() }
        favourites.api = { [weak self] in self?.api() }
        favourites.onUnauthorized = { [weak self] in self?.unauthorized() }
        status.api = { [weak self] in self?.api() }
        status.onUnauthorized = { [weak self] in self?.unauthorized() }
        settings.api = { [weak self] in self?.api() }
        settings.onUnauthorized = { [weak self] in self?.unauthorized() }
        phones.api = { [weak self] in self?.api() }
        phones.onUnauthorized = { [weak self] in self?.unauthorized() }
        pixel.api = { [weak self] in self?.api() }
        pixel.onUnauthorized = { [weak self] in self?.unauthorized() }
        transcript.api = { [weak self] in self?.api() }
        transcript.onUnauthorized = { [weak self] in self?.unauthorized() }
        transcript.onRemembered = { [weak self] in
            guard let self, self.vocabulary.version != nil else { return }
            self.vocabulary.reloadSoon()
        }
        vocabulary.api = { [weak self] in self?.api() }
        vocabulary.onUnauthorized = { [weak self] in self?.unauthorized() }
        conversationSearch.api = { [weak self] in self?.api() }
        conversationSearch.onUnauthorized = { [weak self] in self?.unauthorized() }
        aiStatus.api = { [weak self] in self?.api() }
        aiStatus.onUnauthorized = { [weak self] in self?.unauthorized() }
        live.api = { [weak self] in self?.api() }
        live.onUnauthorized = { [weak self] in self?.unauthorized() }
        whatsapp.api = { [weak self] in self?.api() }
        whatsapp.onUnauthorized = { [weak self] in self?.unauthorized() }
        whatsapp.selfDeviceId = { [weak self] in self?.credentials?.deviceId }
        whatsapp.onAvailability = { [weak self] available in self?.whatsappAvailability(available) }
        whatsapp.smartReplies = local.whatsappSmartReplies
        whatsapp.repliesAskAgain = local.whatsappRepliesAskAgain
        whatsapp.onSmartReplies = { [weak self] on in self?.local.whatsappSmartReplies = on }
        pairing.join = { [weak self] server, mode, pin in await self?.joinWithPin(server, mode: mode, pin: pin) ?? .unreachable }
        settings.onRetentionShortened = { [weak self] in
            guard let self, self.enrolled else { return }
            self.spawn { await self.refreshRecents() }
            self.transcript.retry()
            let query = self.conversationSearch.query
            if !query.isEmpty {
                self.conversationSearch.setQuery("")
                self.conversationSearch.setQuery(query)
            }
        }
        settings.onReceptionist = { [weak self] r in
            guard let self, self.enrolled else { return }
            let available = r?.available == true
            if self.local.assistantAvailable != available { self.local.assistantAvailable = available }
        }
        signedOutByServer = local.signedOutByServer
        onboarded = local.onboarded
        let cachedRecents = cache.load()
        recentsCached = cachedRecents != nil
        recents = RecentsState(entries: (cachedRecents?.entries ?? []).filter { !deletions.hides(call: $0.callId) }, seenUpTo: local.recentsSeenUpTo)
        line.sipCheckedAt = local.lastSipCheckAt
        engine.listener = self
        tokens.onChange = { [weak self] token in self?.pushTokenChanged(token) }
        loadCredentials()
    }

    public var enrolled: Bool { credentials != nil }

    /// The contact for a number from the index in memory (nil before it is built).
    public func contact(for number: String) -> ContactMatch? {
        contactNames.match(number)
    }

    /// The contact for one number looked up in the address book off the main thread, before
    /// the index is built (a VoIP push that launched Link); nil once the index answers.
    public func lookUpContact(_ number: String) async -> ContactMatch? {
        guard enrolled, !contacts.indexed else { return nil }
        return await contacts.lookup(number)
    }

    /// The first name of the contact with this number, for the assistant's greeting: from the
    /// index, or (a push launched Link and the index isn't built) the address book itself.
    func givenName(for number: String) async -> String? {
        guard enrolled else { return nil }
        if contacts.indexed { return contactNames.person(for: number)?.givenName }
        return await contacts.givenName(number)
    }

    /// Settings › Assistant › Decline sends to the assistant.
    public func setDeclineToAssistant(_ on: Bool) {
        declineToAssistant = on
        local.declineToAssistantOff = !on
        log("decline sends to the assistant \(on ? "on" : "off")")
    }

    /// A contact's photo (the address book's thumbnail data), for its avatar; nil without
    /// access, after sign-out or when the contact has none (then the address book isn't
    /// asked). The UI decodes and caches it.
    public func contactPhoto(_ contactId: String) async -> Data? {
        guard enrolled, let person = contactNames.person(id: contactId), person.hasPhoto else { return nil }
        return await contacts.thumbnail(contactId: contactId)
    }

    /// Contacts access was given or its selection changed: build the index again.
    public func contactsChanged() {
        guard enrolled else { return }
        contacts.refresh()
    }

    /// The name this phone enrolls with; the Welcome screen's `enroll --name` command shows it.
    public var phoneName: String { deviceName() }

    /// Reads the Keychain again; the app calls this when protected data becomes available.
    public func loadCredentials() {
        let wasEnrolled = credentials != nil
        do {
            credentials = try store.load()
            credentialsLocked = false
        } catch CredentialStoreError.locked {
            credentialsLocked = true
        } catch {
            log("credentials unreadable: \(error)")
            credentials = nil
        }
        if !wasEnrolled, credentials != nil { whatsapp.reloadOutbox() }
        if !wasEnrolled, credentials != nil, isForeground {
            engine.setForeground(true)
            refresh()
        }
    }

    /// Reads the local state and the recents cache again. The app calls this after the
    /// first unlock since a restart when a VoIP push launched it before that: until then
    /// UserDefaults and the app's files read as empty, so `init` saw defaults.
    public func reloadLocalState() {
        signedOutByServer = local.signedOutByServer
        onboarded = local.onboarded
        declineToAssistant = !local.declineToAssistantOff
        whatsapp.smartReplies = local.whatsappSmartReplies
        whatsapp.repliesAskAgain = local.whatsappRepliesAskAgain
        recents.seenUpTo = local.recentsSeenUpTo
        line.sipCheckedAt = local.lastSipCheckAt
        deletions.reload()
        // Before the first unlock the file could be neither read nor written: what it holds
        // now decides whether the next load writes it.
        let cached = cache.load()
        recentsCached = cached != nil
        if recents.entries.isEmpty, let cached { recents.entries = cached.entries }
        recents.entries.removeAll { deletions.hides(call: $0.callId) }
        sms.reloadLocal()
        favourites.reloadLocal()
        if enrolled { whatsapp.reloadOutbox() }
        engine.mergeDedupe(local.dedupe)
        // A caller that didn't open before the mark could be written.
        if engine.callerUnopened { local.pushKeyStale = true }
    }

    // MARK: Clients

    public func api() -> LinkAPI? {
        guard let c = credentials, let base = URL(string: c.apiBase) else { return nil }
        if let (key, api) = cachedAPI, key == c { return api }
        let token = c.apiToken
        let api = connector.api(base: base, pin: c.pin) { token }
        cachedAPI = (c, api)
        return api
    }

    public func backend() -> CallBackend? {
        guard let c = credentials, let api = api() else { return nil }
        return APICallBackend(api: api, deviceId: c.deviceId, sip: c.sipConfig)
    }

    // MARK: Enrollment's pages

    /// The pages over Welcome: Enter code, or the fingerprint and PIN pages.
    public var enrollPath: [EnrollPage] {
        if page == .enterCode { return [.enterCode] }
        return pairing.onPairPage ? [.pair] : []
    }

    /// Back to Welcome (the back button or the swipe).
    public func enrollPathCleared() {
        if page == .enterCode {
            backToWelcome()
        } else if pairing.onPairPage {
            pairing.back()
        }
    }

    /// Start once when the setup stack first appears. Never interrupt a code or a restored session.
    public func discoverIfNew() {
        guard !signedOutByServer, pendingEnrollLink == nil, page == .welcome, welcomeError == nil else { return }
        connectAtHome()
    }

    /// Welcome's Connect at home.
    public func connectAtHome() {
        guard !enrolled, !credentialsLocked, !welcomeBusy, !enterCode.busy else { return }
        welcomeError = nil
        page = .welcome
        pairing.start()
    }

    /// The pairing page's Use an enrollment code: back to Welcome's code choices.
    public func useCodeInstead() {
        guard !pairing.sending else { return }
        pairing.reset()
    }

    // MARK: Joining with a PIN on the home Wi-Fi

    /// Sends the PIN to the server found and checked, over TLS that trusts only its key, and
    /// keeps the credentials as an enrollment does. The PIN is never logged.
    func joinWithPin(_ server: FoundServer, mode: PairingMode, pin: String) async -> PairAttempt {
        guard !enrolled, !credentialsLocked, let base = URL(string: server.apiBase) else { return .failed(PairingText.incomplete) }
        let api = connector.api(base: base, pin: server.pin) { nil }
        tokens.register()
        let push = tokens.token.map { PushRegistration.voip(token: $0, environment: tokens.environment, alertToken: tokens.alert.sent) }
        do {
            let r = try await api.pair(PairingRequest(mode: mode, pin: pin, deviceName: deviceName(), appVersion: appVersion, push: push))
            // Enrolled another way meanwhile (a code): keep that one.
            guard !enrolled else { return .enrolled }
            if let message = adopt(r, apiBase: server.apiBase, pin: server.pin, push: push) {
                return .failed(message == Self.incompleteAnswer ? PairingText.incomplete : message)
            }
            log("joined with a pin mode=\(mode.rawValue) device=\(r.device.deviceId)")
            return .enrolled
        } catch let e as APIError {
            return .refused(e)
        } catch {
            return error.isPinMismatch ? .pinMismatch : .unreachable
        }
    }

    // MARK: Enrollment by hand

    public func openEnterCode() {
        welcomeError = nil
        page = .enterCode
    }

    public func backToWelcome() {
        guard !enterCode.busy else { return }
        probed = nil
        enterCode.pinPrefix = nil
        enterCode.error = nil
        page = .welcome
    }

    public func setAddress(_ value: String) {
        probed = nil
        enterCode.address = value
        enterCode.pinPrefix = nil
        enterCode.error = nil
    }

    public func setCode(_ value: String) {
        enterCode.code = value.uppercased()
        enterCode.error = nil
    }

    /// Reads the server's key so the person can compare its pin; the code isn't sent yet.
    public func connect() {
        guard !enterCode.busy else { return }
        guard EnrollLink.normalizeCode(enterCode.code) != nil else {
            enterCode.error = Self.badCode
            return
        }
        guard let base = EnrollLink.normalizeApi(enterCode.address), let url = URL(string: base) else {
            enterCode.error = "Use the Link server's home or Tailscale address."
            return
        }
        enterCode.busy = true
        enterCode.error = nil
        spawn {
            do {
                let pin = try await self.connector.probePin(base: url)
                self.probed = (base, pin)
                self.enterCode.busy = false
                self.enterCode.pinPrefix = Pins.displayPrefix(pin)
            } catch {
                self.enterCode.busy = false
                self.enterCode.error = Self.unreachable
            }
        }
    }

    public func pinMatches() {
        guard !enterCode.busy, !welcomeBusy, let p = probed else { return }
        guard let code = EnrollLink.normalizeCode(enterCode.code) else {
            enterCode.error = Self.badCode
            return
        }
        enterCode.busy = true
        enterCode.error = nil
        spawn {
            let error = await self.enroll(EnrollTarget(apiBase: p.apiBase, code: code, pin: p.pin))
            if let error {
                self.enterCode.busy = false
                self.enterCode.error = error
            } else {
                self.probed = nil
                self.enterCode = EnterCodeState()
                self.page = .welcome
            }
        }
    }

    /// "Pin is different": stop without sending the code.
    public func pinDifferent() {
        probed = nil
        enterCode.pinPrefix = nil
        enterCode.error = Self.pinMismatch
    }

    // MARK: Enrollment from a QR code or link

    public func enrollFromLink(_ link: String) {
        page = .welcome
        switch EnrollLink.parse(link) {
        case .bad(let why):
            welcomeError = "This code can't be used: \(why)."
        case .ok(let target):
            guard !welcomeBusy, !enterCode.busy else { return }
            if enrolled {
                welcomeError = "This phone is already enrolled. Sign out first to enroll it again."
                return
            }
            welcomeBusy = true
            welcomeError = nil
            spawn {
                let error = await self.enroll(target)
                self.welcomeBusy = false
                self.welcomeError = error
            }
        }
    }

    /// External `link://enroll` links ask for confirmation before contacting the server.
    public func requestEnrollFromExternalLink(_ link: String) {
        guard !enrolled, !credentialsLocked, !welcomeBusy, !enterCode.busy, !pairing.sending else { return }
        pairing.reset()
        page = .welcome
        switch EnrollLink.parse(link) {
        case .bad(let why):
            pendingEnrollLink = nil
            welcomeError = "This code can't be used: \(why)."
        case .ok(let target):
            welcomeError = nil
            pendingEnrollLink = PendingEnrollLink(
                target: target,
                host: target.host,
                pinPrefix: Pins.displayPrefix(target.pin)
            )
        }
    }

    public func confirmExternalEnroll() {
        guard let pending = pendingEnrollLink, !welcomeBusy, !enterCode.busy else { return }
        pendingEnrollLink = nil
        guard !enrolled else { return }
        welcomeBusy = true
        welcomeError = nil
        spawn {
            let error = await self.enroll(pending.target)
            self.welcomeBusy = false
            self.welcomeError = error
        }
    }

    public func dismissExternalEnroll() {
        pendingEnrollLink = nil
    }

    public func scanFailed(_ message: String = "Couldn't open the camera. Enter the code by hand instead.") {
        welcomeError = message
    }

    /// Returns nil when enrolled, or the message to show.
    public func enroll(_ target: EnrollTarget) async -> String? {
        guard let base = URL(string: target.apiBase) else { return Self.unreachable }
        let api = connector.api(base: base, pin: target.pin) { nil }
        tokens.register()
        let push = tokens.token.map { PushRegistration.voip(token: $0, environment: tokens.environment, alertToken: tokens.alert.sent) }
        do {
            let r = try await api.enroll(EnrollRequest(code: target.code, deviceName: deviceName(), appVersion: appVersion, push: push))
            return adopt(r, apiBase: target.apiBase, pin: target.pin, push: push)
        } catch let e as APIError {
            if e.httpStatus == 403 || e.code == "enrollment_code_invalid" {
                return "That code didn't work. Codes work once and expire after 10 minutes. Make a new one on the server."
            }
            if e.httpStatus == 429 { return "Too many tries. Try again in \(Self.minutes(e.retryAfterS))." }
            if e.code == "device_limit_reached" { return "The server already has 8 phones." }
            return "The server refused to enroll this phone (\(e.code))."
        } catch {
            return error.isPinMismatch ? Self.pinMismatch : Self.unreachable
        }
    }

    /// Keeps an enrollment's answer (a code's or a PIN's): the credentials in the Keychain, then
    /// the line, push, SIP and the lists. Returns nil when enrolled, or the message to show.
    private func adopt(_ r: EnrollResponse, apiBase: String, pin: String, push: PushRegistration?) -> String? {
        guard let apiToken = r.credentials.apiToken, !apiToken.isEmpty,
              let sipPassword = r.credentials.sipPassword, !sipPassword.isEmpty
        else { return Self.incompleteAnswer }
        let c = Credentials(
            apiBase: apiBase, pin: pin, deviceId: r.device.deviceId, deviceName: r.device.name,
            enrolledAt: r.device.createdAt, apiToken: apiToken, sipUsername: r.sip.username,
            sipPassword: sipPassword, sipRealm: r.sip.realm, sipPort: r.sip.port, sipTransports: r.sip.transports,
            pushKey: r.credentials.pushKey.flatMap { CallerSeal.validKey($0) ? $0 : nil },
            serverAddresses: ServerAddress.learned(r.device.serverAddresses)
        )
        do {
            try store.save(c)
        } catch {
            return "Couldn't keep the credentials in the Keychain. Try again."
        }
        local.signedOutByServer = false
        signedOutByServer = false
        // A new push key: no earlier caller's failure applies to it.
        local.pushKeyStale = false
        engine.callerUnopened = false
        credentials = c
        credentialsLocked = false
        line = LineState(reachable: true, device: r.device, sipCheckedAt: local.lastSipCheckAt)
        log("enrolled device=\(c.deviceId)")
        // WhatsApp's outbox for this enrollment, and Link in front for it (marking chats read)
        // when the enrollment happened on screen.
        whatsapp.reloadOutbox()
        whatsapp.setForeground(isForeground)
        // Enrolled: a search or a PIN page left over from Welcome goes.
        if pairing.phase != .idle, !pairing.sending { pairing.reset() }
        contacts.refresh()
        if isForeground { engine.setForeground(true) }
        spawn {
            // A token that arrived during enrollment, or one the request didn't carry.
            if push == nil || r.device.push.registered == false || self.tokens.alert.sent != push?.alertToken { await self.sendPushToken() }
            _ = await self.checkSip()
            await self.refreshRecents()
            await self.favourites.reload()
        }
        return nil
    }

    static func minutes(_ seconds: Int?) -> String {
        let s = seconds ?? 60
        return s < 90 ? "\(s) seconds" : "\((s + 59) / 60) minutes"
    }

    /// The Permissions step was shown (or skipped with Later).
    public func finishOnboarding() {
        onboarded = true
        local.onboarded = true
    }

    // MARK: Line state, push, recents

    /// On launch and when the app comes to the foreground.
    public func refresh() {
        guard enrolled, refreshTask == nil else { return }
        // The loads don't wait for each other: each is one or a few requests to the same
        // server, and the screens fill in as their answers come.
        refreshTask = Task { @MainActor [weak self] in
            guard let self else { return }
            await withTaskGroup(of: Void.self) { group in
                group.addTask { await self.refreshDevice() }
                group.addTask { await self.refreshRecents() }
                group.addTask { await self.sms.reload() }
                group.addTask { await self.favourites.reload() }
                group.addTask { await self.settings.reload() }
                group.addTask { await self.whatsapp.refresh() }
            }
            self.refreshTask = nil
        }
    }

    public func foreground(_ onScreen: Bool) {
        isForeground = onScreen
        engine.setForeground(onScreen && enrolled)
        // Quiet hours' timer runs only in front; the refresh below reads them again.
        settings.setForeground(onScreen)
        // Phones' access ends in the background: the check comes again next time. So does
        // WhatsApp's, with its QR code.
        whatsapp.setForeground(onScreen)
        if !onScreen {
            phones.lock()
            whatsapp.lock()
        }
        // A PIN being typed is forgotten in the background; Welcome looks again in front.
        if !enrolled { onScreen ? pairing.foregrounded() : pairing.backgrounded() }
        if onScreen {
            if let c = credentials, c.knownApiBases.count > 1 {
                // The address first (contract 3.1), so the loads go to the one chosen; a switch
                // loads everything itself.
                spawn { if await !self.chooseServer(.foreground) { self.refresh() } }
            } else {
                refresh()
            }
            // The index is built (again) on foreground, never for a push in the background.
            if enrolled { contacts.refresh() }
        }
    }

    /// The registration this phone sends: the VoIP token, the alert token (the last known
    /// one while iOS hasn't answered since launch; left out only when notifications are
    /// off, which unregisters it on the server) and the app's version, every time.
    private func registration(_ token: String) -> PushRegistration {
        .voip(
            token: token, environment: tokens.environment, alertToken: tokens.alert.sent, appVersion: appVersion,
            whatsappAlerts: wantsWhatsAppAlerts ? true : nil
        )
    }

    /// WhatsApp alerts are asked for only from a server whose WhatsApp status answered `200`
    /// (an older one refuses the field), and only while notifications are allowed.
    private var wantsWhatsAppAlerts: Bool { local.whatsappSeen && tokens.alert != .off }

    /// The WhatsApp status answered `200` (true) or `404` (false): the registration follows.
    private func whatsappAvailability(_ available: Bool) {
        guard enrolled, local.whatsappSeen != available else { return }
        local.whatsappSeen = available
        guard tokens.token != nil, wantsWhatsAppAlerts != local.whatsappAlertsSent else { return }
        spawn { await self.sendPushToken() }
    }

    /// The server's registration differs from what this phone would send. For the alert
    /// token only "off while the server has one" counts: a token on its way registers when
    /// it arrives, and one the server dropped is asked of iOS again (`checkAlertToken`).
    private func needsRegistration(_ device: DeviceView) -> Bool {
        guard tokens.token != nil else { return false }
        return !device.push.registered || device.appVersion != appVersion || device.push.environment != tokens.environment.rawValue
            || (tokens.alert == .off && device.push.alertRegistered) || wantsWhatsAppAlerts != local.whatsappAlertsSent
    }

    /// The server has no alert token although notifications are allowed and iOS gave one:
    /// APNs refused it (or it never arrived). Sending the same token again would only be
    /// refused again, so iOS is asked for it instead; its answer is registered when it
    /// comes. Once until the server has a token again (or the answer's registration didn't
    /// reach it), so a token APNs keeps refusing isn't asked for over and over. Nothing while
    /// the phone is paused on the server: its answer couldn't be registered.
    private func checkAlertToken(_ device: DeviceView) {
        guard device.enabled else { return }
        if device.push.alertRegistered { alertRenewed = false }
        guard enrolled, device.push.registered, !device.push.alertRegistered, case .token = tokens.alert, !alertRenewed else { return }
        alertRenewed = true
        log("alert token not registered on the server; asking iOS for it again")
        tokens.renewAlertToken()
    }

    /// Reads the device and settles its push registration, alert token and push key. An
    /// answer that arrives after the phone was signed out (or enrolled again) belongs to the
    /// device that asked and is ignored: a late 401 can't sign out the new one.
    public func refreshDevice() async {
        guard let deviceId = credentials?.deviceId, let base = credentials?.apiBase, let api = api() else { return }
        let wasPinMismatch = line.pinMismatch
        line.checking = true
        do {
            var device = try await api.deviceSelf()
            // Another address chosen meanwhile: its own read says how the line is.
            guard credentials?.deviceId == deviceId, credentials?.apiBase == base else { return }
            learnServerAddresses(device.serverAddresses)
            // The server answered with its pinned key.
            line.pinMismatch = false
            if needsRegistration(device) {
                // In turn with the registrations token changes send; it handles its failures.
                guard let registered = await sendPushToken() else {
                    guard credentials?.deviceId == deviceId else { return }
                    line.checking = false
                    if wasPinMismatch, !line.pinMismatch { engine.retryStream() }
                    return
                }
                device = registered
            }
            guard credentials?.deviceId == deviceId else { return }
            line.reachable = true
            line.device = device
            line.disabled = !device.enabled
            line.pinMismatch = false
            line.checking = false
            whatsappAccess(enabled: device.enabled)
            if wasPinMismatch { engine.retryStream() }
            checkAlertToken(device)
            await askForPushKey(device)
        } catch let e as APIError {
            guard credentials?.deviceId == deviceId, credentials?.apiBase == base else { return }
            line.reachable = true
            line.pinMismatch = false
            line.checking = false
            if e.code == "device_disabled" {
                line.disabled = true
                whatsapp.suspend()
            }
            if e.httpStatus == 401 {
                unauthorized()
            } else if wasPinMismatch {
                engine.retryStream()
            }
        } catch {
            guard credentials?.deviceId == deviceId, credentials?.apiBase == base else { return }
            line.reachable = false
            line.pinMismatch = error.isPinMismatch
            line.checking = false
            if error.isPinMismatch { whatsapp.suspend() }
            // The address in use can't be reached: maybe another of the server's can.
            if !error.isPinMismatch && !(error is CancellationError) { spawn { await self.chooseServer(.unreachable) } }
        }
    }

    /// The server's addresses from its answer (`GET /v1/devices/self`, the switch's check): the
    /// whole list replaces the one kept; an empty or missing list keeps it.
    private func learnServerAddresses(_ list: [String]) {
        guard var c = credentials, let learned = ServerAddress.learned(list), learned != c.serverAddresses else { return }
        c.serverAddresses = learned
        do {
            try store.save(c)
        } catch {
            log("server addresses not kept: \(error)")
        }
        credentials = c
    }

    private func pushTokenChanged(_ token: String?) {
        guard token != nil, enrolled else { return }
        spawn { await self.sendPushToken() }
    }

    /// Asks for a push key (contract section 3) when the phone has none (enrolled before push
    /// keys), when the server says it holds none for this phone (`push_key_set` false: its
    /// state was restored from before the key) or when a call's caller didn't open with it
    /// (`LocalState.pushKeyStale`). Until then the pushes' callers can't be read and calls
    /// ring as "Link" first. Asked once until a refresh finds the key working again, so a
    /// server that refuses is asked once per launch and a key lost later is replaced
    /// without a restart; the old key is kept until a new one is stored. Not reached, a
    /// server error, too many requests or a paused phone is asked again at the next refresh.
    private func askForPushKey(_ device: DeviceView) async {
        guard let c = credentials, let api = api() else { return }
        let stale = local.pushKeyStale || engine.callerUnopened
        guard c.pushKey == nil || !device.pushKeySet || stale else {
            pushKeyAsked = false
            return
        }
        guard !pushKeyAsked else { return }
        pushKeyAsked = true
        if c.pushKey != nil { log("push key not working (server has one: \(device.pushKeySet)); asking for a new one") }
        do {
            let r = try await api.rotate(.pushKeyOnly)
            guard let key = r.credentials.pushKey, CallerSeal.validKey(key) else {
                log("push key rotation answered without a key")
                return
            }
            guard var now = credentials, now.deviceId == c.deviceId else { return }
            now.pushKey = key
            do {
                try store.save(now)
            } catch {
                // Asked again at the next launch; the server then issues another.
                log("push key not kept: \(error)")
                return
            }
            credentials = now
            local.pushKeyStale = false
            engine.callerUnopened = false
            log("push key received")
        } catch let e as APIError {
            // A late answer for a device signed out since: not this phone's to act on.
            guard credentials?.deviceId == c.deviceId else { return }
            log("push key not issued: \(e.code)")
            if e.httpStatus == 401 { unauthorized() }
            // Only a refusal of the request itself waits for the next launch.
            if e.isTransient { pushKeyAsked = false }
        } catch {
            guard credentials?.deviceId == c.deviceId else { return }
            // Not reached: asked again on the next refresh.
            pushKeyAsked = false
        }
    }

    /// Sends the push registration with the tokens as they are now, one at a time: asked
    /// while one is on its way, that one sends again after it with the latest tokens (two
    /// in flight could arrive the other way round and leave the server with the older).
    /// Returns the device as the last registration left it; nil when it failed or there
    /// was nothing to send.
    @discardableResult
    private func sendPushToken() async -> DeviceView? {
        registerAgain = true
        if let registering { return await registering.value }
        let task = Task { @MainActor [weak self] () -> DeviceView? in
            var device: DeviceView?
            while let self, self.registerAgain {
                self.registerAgain = false
                device = await self.registerOnce()
            }
            // No suspension since the loop's last check: a change from here on starts anew.
            self?.registering = nil
            return device
        }
        registering = task
        return await task.value
    }

    /// Sends one registration. Its answer is ignored when the phone was signed out (or
    /// enrolled again) while it was on its way: it belongs to the device that sent it.
    private func registerOnce() async -> DeviceView? {
        guard let api = api(), let token = tokens.token, let deviceId = credentials?.deviceId else { return nil }
        var request = registration(token)
        do {
            let device: DeviceView
            do {
                device = try await api.registerPush(request)
            } catch let e as APIError where request.whatsappAlerts == true &&
                ((e.httpStatus == 400 && e.code == "bad_request") ||
                 (e.code == "invalid_field" && e.field == "whatsapp_alerts")) {
                // Pre-WhatsApp servers reject unknown fields with a generic 400.
                // Retry the same call and SMS tokens once. Only a successful
                // fallback confirms that the extra field was the problem.
                guard credentials?.deviceId == deviceId else { return nil }
                request.whatsappAlerts = nil
                device = try await api.registerPush(request)
                guard credentials?.deviceId == deviceId else { return nil }
                local.whatsappSeen = false
                log("push registered without whatsapp_alerts")
            }
            guard credentials?.deviceId == deviceId else { return nil }
            local.whatsappAlertsSent = request.whatsappAlerts == true
            line.device = device
            line.reachable = true
            line.disabled = !device.enabled
            line.pinMismatch = false
            return device
        } catch let e as APIError {
            guard credentials?.deviceId == deviceId else { return nil }
            line.reachable = true
            line.pinMismatch = false
            if e.httpStatus == 401 { unauthorized() }
            if e.code == "device_disabled" {
                line.disabled = true
                whatsapp.suspend()
            }
            // A renewed alert token may not have reached the server: asked for again.
            if e.isTransient { alertRenewed = false }
        } catch {
            guard credentials?.deviceId == deviceId else { return nil }
            line.reachable = false
            if error.isPinMismatch { line.pinMismatch = true }
            // A renewed alert token may not have reached the server: asked for again.
            alertRenewed = false
        }
        return nil
    }

    public func refreshRecents() async {
        guard api() != nil else { return }
        // Deletes that didn't reach the server yet go first: the list then comes without them.
        await sendCallDeletes()
        guard let api = api() else { return }
        // Reads may overlap (pull to refresh, an event, a push): the newest one started wins,
        // so a slower, older read never puts older calls back (a label Link added since).
        recentsReads += 1
        let read = recentsReads
        let deviceId = credentials?.deviceId
        recentsReading += 1
        recents.refreshing = true
        defer {
            recentsReading -= 1
            if recentsReading == 0 { recents.refreshing = false }
        }
        do {
            var entries: [HistoryEntry] = []
            var before: String?
            var seenCursors: Set<String> = []
            repeat {
                let page = try await api.history(limit: 100, before: before)
                if page.entries.isEmpty { break }
                entries += page.entries
                if let next = page.nextBefore, seenCursors.insert(next).inserted {
                    before = next
                } else {
                    before = nil
                }
            } while before != nil && entries.count < RecentsLimits.cached
            guard read > recentsShown else {
                log("recents read \(read) older than the one shown; dropped")
                return
            }
            recentsShown = read
            // What the server no longer lists needs hiding no more; the rest of what was
            // deleted here stays hidden.
            deletions.pruneCalls(listed: Set(entries.map(\.callId)))
            let list = Array(entries.prefix(RecentsLimits.cached)).filter { !deletions.hides(call: $0.callId) }
            if list != recents.entries || !recentsCached {
                cache.save(HistoryResponse(entries: list))
                recentsCached = true
            }
            recents.entries = list
            recents.loaded = true
            recents.offline = false
        } catch let e as APIError {
            recents.loaded = true
            // Only for the phone that asked: not after a sign-out (or enrolling again) meanwhile.
            if e.httpStatus == 401, read > recentsShown, credentials?.deviceId == deviceId { unauthorized() }
        } catch {
            recents.loaded = true
            // A newer read got through meanwhile: Link is reachable.
            if read > recentsShown { recents.offline = true }
        }
    }

    /// Deletes calls from the shared history (a folded row: every call it stands for): gone
    /// from Recents at once, here and (through the server) on every phone. Not sent yet, they
    /// stay hidden and are sent again at the next load.
    public func deleteCalls(_ ids: [String]) {
        guard enrolled else { return }
        let known = Set(recents.entries.map(\.callId))
        var seen = Set<String>()
        let ids = ids.filter { known.contains($0) && seen.insert($0).inserted }
        guard !ids.isEmpty else { return }
        deletions.deleteCalls(ids)
        removeCalls(Set(ids))
        transcript.deleted(ids)
        log("recents delete calls=\(ids.count)")
        spawn { await self.sendCallDeletes() }
    }

    private func removeCalls(_ ids: Set<String>) {
        conversationSearch.remove(ids)
        let kept = recents.entries.filter { !ids.contains($0.callId) }
        guard kept.count != recents.entries.count else { return }
        recents.entries = kept
        cache.save(HistoryResponse(entries: kept))
    }

    /// Sends the call deletes the server hasn't confirmed, one run at a time: asked while one
    /// runs, it runs again after it with what's waiting then.
    func sendCallDeletes() async {
        deleteCallsAgain = true
        if let deletingCalls {
            await deletingCalls.value
            return
        }
        let task = Task { @MainActor [weak self] in
            while let self, self.deleteCallsAgain {
                self.deleteCallsAgain = false
                guard await self.sendCallDeletesOnce() else { break }
            }
            self?.deletingCalls = nil
        }
        deletingCalls = task
        await task.value
    }

    /// One pass over what's waiting; false when the server can't be reached or the phone
    /// was signed out (the rest waits for the next load).
    private func sendCallDeletesOnce() async -> Bool {
        let waiting = deletions.items.pendingCalls
        guard !waiting.isEmpty else { return true }
        guard let api = api(), let deviceId = credentials?.deviceId else { return false }
        for chunk in waiting.chunked(HistoryDeleteRequest.maxIds) {
            do {
                try await api.deleteHistory(HistoryDeleteRequest(callIds: chunk))
                guard credentials?.deviceId == deviceId else { return false }
                deletions.settleCalls(chunk)
                log("recents delete sent calls=\(chunk.count)")
            } catch {
                // A late answer for a device signed out since: not this phone's to act on.
                guard credentials?.deviceId == deviceId else { return false }
                switch DeleteOutcome.of(error) {
                case .hideHere(let why):
                    deletions.settleCalls(chunk)
                    log("recents delete calls=\(chunk.count) kept on this phone only: \(why)")
                case .unauthorized:
                    unauthorized()
                    return false
                case .later(let why):
                    log("recents delete calls=\(chunk.count) not sent yet: \(why)")
                    return false
                }
            }
        }
        return true
    }

    /// Opening Recents marks every missed call so far as seen on this phone.
    public func markRecentsSeen() {
        let newest = recents.entries.compactMap { Timestamp.parse($0.endedAt) }.max() ?? now()
        let seen = max(newest, recents.seenUpTo ?? .distantPast)
        local.recentsSeenUpTo = seen
        recents.seenUpTo = seen
        notices.clearMissed()
    }

    /// Settings › Check connection: the API, then a one-off SIP REGISTER.
    public func checkConnection() {
        guard !checking else { return }
        checking = true
        spawn {
            await self.refreshDevice()
            if self.line.reachable == true { _ = await self.checkSip() }
            self.checking = false
        }
    }

    @discardableResult
    public func checkSip() async -> Bool {
        guard let c = credentials else { return false }
        let ok = await sip.checkAccount(c.sipConfig)
        if ok {
            let at = now()
            local.lastSipCheckAt = at
            line.sipOk = true
            line.sipCheckedAt = at
        } else {
            line.sipOk = false
        }
        return ok
    }

    // MARK: Server address

    /// Settings › Server address: opens the sheet, the input empty, the address before the
    /// last switch offered.
    public func openAddressChange() {
        guard let c = credentials, addressChange == nil else { return }
        addressGeneration += 1
        addressChange = AddressChangeState(previous: c.previousApiBase.map(ServerAddress.display))
    }

    /// The typed address changed: back to typing, and a check on its way is forgotten.
    public func setAddressInput(_ value: String) {
        guard var a = addressChange, a.step != .saving else { return }
        if a.step == .checking { stopAddressTask() }
        a.input = value
        a.step = .edit
        a.error = nil
        a.candidate = nil
        a.display = nil
        a.kind = nil
        a.pinPrefix = nil
        addressChange = a
    }

    /// "Use … again": the address before the last switch, checked at once.
    public func useAddressAgain() {
        guard let c = credentials, let prev = c.previousApiBase, let a = addressChange, !a.busy else { return }
        setAddressInput(ServerAddress.input(for: prev, current: c.apiBase))
        checkAddress()
    }

    /// Checks that the server at the typed address has the enrolled key, without the token:
    /// an unauthenticated health request over a connection pinned to the enrolled pin.
    public func checkAddress() {
        guard let c = credentials, var a = addressChange, a.step == .edit else { return }
        if engine.call?.isLive == true { return addressFailed(AddressText.callLive) }
        guard let new = ServerAddress.normalize(a.input, current: c.apiBase), let url = URL(string: new) else {
            return addressFailed(AddressText.notPrivate)
        }
        guard new != c.apiBase else { return addressFailed(AddressText.same) }
        stopAddressTask()
        let gen = addressGeneration
        a.step = .checking
        a.error = nil
        addressChange = a
        let api = connector.api(base: url, pin: c.pin) { nil }
        addressTask = spawn {
            var failure: String?
            do {
                _ = try await api.health()
            } catch {
                failure = Self.addressFailure(error, sentToken: false)
            }
            guard self.addressGeneration == gen, var now = self.addressChange, now.step == .checking else { return }
            self.addressTask = nil
            if let failure { return self.addressFailed(failure) }
            now.step = .confirm
            now.candidate = new
            now.display = ServerAddress.display(new)
            now.kind = ServerAddress.kind(of: new)
            now.pinPrefix = Pins.displayPrefix(c.pin)
            self.addressChange = now
        }
    }

    /// "Switch": the token goes only to the server already proven to hold the enrolled key,
    /// which must know this phone; then its SIP account is checked there (unless the phone is
    /// paused: the server keeps no SIP account for it), and only then is the new address
    /// saved. Any failure changes nothing, and a 401 there never signs this phone out.
    public func confirmAddress() {
        guard let c = credentials, let a = addressChange, a.step == .confirm, let new = a.candidate, let url = URL(string: new) else { return }
        if engine.call?.isLive == true { return addressFailed(AddressText.callLive) }
        stopAddressTask()
        let gen = addressGeneration
        var saving = a
        saving.step = .saving
        saving.error = nil
        addressChange = saving
        let token = c.apiToken
        let api = connector.api(base: url, pin: c.pin) { token }
        var moved = c
        moved.apiBase = new
        let sipConfig = moved.sipConfig
        addressTask = spawn {
            // Nil for a phone paused on the server: it matched this phone's token (so it knows
            // it) and refuses everything else with device_disabled.
            let device: DeviceView?
            do {
                device = try await api.deviceSelf()
            } catch let e as APIError where e.code == "device_disabled" {
                device = nil
            } catch {
                guard self.addressSaving(gen) else { return }
                return self.addressFailed(Self.addressFailure(error, sentToken: true))
            }
            guard self.addressSaving(gen) else { return }
            if let device, device.deviceId != c.deviceId { return self.addressFailed(AddressText.unknownDevice) }
            let sipChecked = device?.enabled == true
            if sipChecked {
                let ok = await self.sip.checkAccount(sipConfig)
                guard self.addressSaving(gen) else { return }
                guard ok else { return self.addressFailed(AddressText.sipFailed) }
            }
            if self.engine.call?.isLive == true { return self.addressFailed(AddressText.callLive) }
            // Signed out, enrolled again or switched meanwhile: nothing of this applies.
            guard let now = self.credentials, now.deviceId == c.deviceId, now.apiBase == c.apiBase else {
                return self.closeAddressChange()
            }
            var next = now
            next.apiBase = new
            next.previousApiBase = now.apiBase
            if let learned = device.flatMap({ ServerAddress.learned($0.serverAddresses) }) { next.serverAddresses = learned }
            do {
                try self.store.save(next)
            } catch {
                self.log("server address not saved: \(error)")
                return self.addressFailed(AddressText.saveFailed)
            }
            self.credentials = next
            self.line.reachable = true
            if let device { self.line.device = device }
            self.line.disabled = !sipChecked
            self.line.pinMismatch = false
            if sipChecked {
                let at = self.now()
                self.line.sipOk = true
                self.line.sipCheckedAt = at
                self.local.lastSipCheckAt = at
            }
            self.engine.serverChanged()
            // This task is done: closing mustn't cancel it under the loads below.
            self.addressTask = nil
            self.closeAddressChange()
            self.log("server address changed (\(ServerAddress.kind(of: new) == .tailscale ? "tailscale" : "home network"))")
            self.spawn {
                await withTaskGroup(of: Void.self) { group in
                    group.addTask { await self.refreshRecents() }
                    group.addTask { await self.sms.reload() }
                    group.addTask { await self.favourites.reload() }
                }
            }
        }
    }

    /// Closes the sheet; nothing changes. Not while the switch is being saved.
    public func cancelAddressChange() {
        guard let a = addressChange, a.step != .saving else { return }
        closeAddressChange()
    }

    private func closeAddressChange() {
        stopAddressTask()
        addressChange = nil
    }

    /// Forgets the check or switch on its way: its answer is ignored.
    private func stopAddressTask() {
        addressGeneration += 1
        addressTask?.cancel()
        addressTask = nil
    }

    private func addressSaving(_ gen: Int) -> Bool {
        addressGeneration == gen && addressChange?.step == .saving
    }

    /// Back to typing with `message`; the input stays.
    private func addressFailed(_ message: String) {
        guard var a = addressChange else { return }
        addressTask = nil
        a.step = .edit
        a.error = message
        a.candidate = nil
        a.display = nil
        a.kind = nil
        a.pinPrefix = nil
        addressChange = a
    }

    /// The message for a failed request at the new address. A 401 to a request that carried
    /// the token: that server doesn't know this phone (never a sign-out).
    private static func addressFailure(_ error: Error, sentToken: Bool) -> String {
        if error.isPinMismatch { return AddressText.pinMismatch }
        if let e = error as? APIError {
            return sentToken && e.httpStatus == 401 ? AddressText.unknownDevice : AddressText.refused(e.code)
        }
        return AddressText.unreachable
    }

    // MARK: Choosing the server's address (contract 3.1)

    /// Why the address is chosen again.
    public enum ServerChoiceReason: Sendable, Equatable {
        /// Launch or back in the foreground.
        case foreground
        /// The phone's network changed (Wi-Fi, mobile data, a VPN such as Tailscale).
        case network
        /// A request or the event stream couldn't reach the address in use.
        case unreachable
        /// The answer to a ringing call couldn't reach it (`CallEngine.serverUnreachable`).
        case answer
        /// A call ended that a choice waited for.
        case callEnded
    }

    /// Failures (and foregrounds) within this many seconds of the last choice don't check again.
    public static let unreachableRecheck: TimeInterval = 15
    /// Network changes this close together are one change.
    public static let networkSettle: TimeInterval = 1

    /// The phone's network changed: once it has settled (`networkSettle`), the address is
    /// chosen again. The app calls this on every path change.
    public func networkChanged() {
        guard enrolled else { return }
        networkTimer?.cancel()
        networkTimer = clock.schedule(after: Self.networkSettle) { [weak self] in
            guard let self else { return }
            self.networkTimer = nil
            self.spawn { await self.chooseServer(.network) }
        }
    }

    /// Checks the server's addresses in order (`ServerAddress.order`, `ServerChooser`) and
    /// switches to the first that answers. True when the address changed. Nothing with one
    /// known address. Never during a call: then it is chosen when the call ends; only a ring
    /// this phone hasn't answered yet (`CallEngine.serverMayMove`) may move, when the address in
    /// use can't be reached. Triggers while a choice is on its way wait for it (a network change
    /// checks once more after it); failures and foregrounds soon after a choice don't check again.
    @discardableResult
    public func chooseServer(_ reason: ServerChoiceReason) async -> Bool {
        guard let c = credentials, c.knownApiBases.count > 1 else { return false }
        let failure = reason == .unreachable || reason == .answer
        let mayMove = engine.call?.isLive != true || (failure && engine.serverMayMove)
        guard mayMove else {
            chooseAfterCall = true
            return false
        }
        if failure { ringMoveAllowed = true }
        if let choosing {
            if reason == .network { chooseAgain = true }
            return await choosing.value
        }
        if reason == .unreachable || reason == .foreground, let last = lastChoiceAt, now().timeIntervalSince(last) < Self.unreachableRecheck {
            ringMoveAllowed = false
            return false
        }
        chooseAgain = true
        let task = Task { @MainActor [weak self] () -> Bool in
            var changed = false
            while let self, self.chooseAgain {
                self.chooseAgain = false
                if await self.chooseOnce() { changed = true }
            }
            // No suspension since the loop's last check: a trigger from here on starts anew.
            self?.choosing = nil
            self?.ringMoveAllowed = false
            self?.lastChoiceAt = self?.now()
            return changed
        }
        choosing = task
        return await task.value
    }

    /// One round of checks; true when it switched.
    private func chooseOnce() async -> Bool {
        guard let c = credentials else { return false }
        let order = ServerAddress.order(c.knownApiBases, onHomeNetwork: onHomeNetwork(c.knownApiBases))
        guard order.count > 1 else { return false }
        let choice = await ServerChooser.choose(order, pin: c.pin, connector: connector)
        // Signed out, enrolled again or switched by hand meanwhile: this round is about the
        // server as it was.
        guard let now = credentials, now.deviceId == c.deviceId, now.pin == c.pin, now.apiBase == c.apiBase else { return false }
        switch choice {
        case .noneAnswered:
            log("server address: none answered; kept")
            return false
        case .pinMismatch(let address):
            // Reported as any other key: the search never goes on to another address.
            log("server address: another key at the \(ServerAddress.kind(of: address).wire) address; kept")
            pinMismatch()
            return false
        case .answered(let address):
            guard address != now.apiBase else { return false }
            guard engine.call?.isLive != true || (ringMoveAllowed && engine.serverMayMove) else {
                chooseAfterCall = true
                return false
            }
            // A switch by hand being saved goes first.
            guard addressChange?.step != .saving else { return false }
            var next = now
            next.apiBase = address
            next.previousApiBase = now.apiBase
            do {
                try store.save(next)
            } catch {
                log("server address not saved: \(error)")
                return false
            }
            credentials = next
            line.reachable = true
            line.pinMismatch = false
            if engine.call?.isLive == true { engine.ringServerChanged() } else { engine.serverChanged() }
            log("server address chosen (\(ServerAddress.kind(of: address) == .tailscale ? "tailscale" : "home network"))")
            // Everything again from the chosen address; the device read learns its list there.
            spawn {
                await withTaskGroup(of: Void.self) { group in
                    group.addTask { await self.refreshDevice() }
                    group.addTask { await self.refreshRecents() }
                    group.addTask { await self.sms.reload() }
                    group.addTask { await self.favourites.reload() }
                    group.addTask { await self.settings.reload() }
                }
            }
            return true
        }
    }

    // MARK: Calls from the keypad and recents

    /// Places a call to `raw`; a refusal shows under the number. `fromKeypad`: the dialer's
    /// Transcribe choice goes with it (and is forgotten once it is placed).
    public func call(_ raw: String, fromKeypad: Bool = false) {
        keypadError = engine.place(raw, transcribe: fromKeypad ? keypadTranscribe : nil)
        if fromKeypad && keypadError == nil { keypadTranscribe = nil }
    }

    /// Holding 1 on the empty keypad: Odido's voicemail. A call from the keypad, so with the
    /// keypad's Transcribe choice, like its own Call.
    public func callVoicemail() {
        call(NumberRules.voicemail, fromKeypad: true)
    }

    /// The keypad's Transcribe switch, for the next call from it.
    public func setKeypadTranscribe(_ on: Bool) {
        keypadTranscribe = on == settings.transcripts?.enabled ? nil : on
    }

    // MARK: The call the assistant has (contract 4.16)

    /// Its view opened: what this phone knows of the call shows at once, then Link's.
    public func openAssistantCall(_ callId: String) {
        let known = assistantView.flatMap { $0.view.callId == callId ? $0.view : nil }
        live.open(callId, known: known)
    }

    /// The caller of the call whose view is open, as Recents names them; nil until its view is
    /// known.
    public var liveCaller: AssistantCallUi? {
        guard let id = live.callId, let v = live.view ?? assistantView.flatMap({ $0.view.callId == id ? $0.view : nil }) else { return nil }
        var caller = AssistantCallUi(v, contact: contactNames.match(v.remote.shownNumber))
        caller.callId = id
        // The label stays once set: an older view the live view still holds keeps it too.
        if !caller.suspectedSpam, let seen = assistantView?.view, seen.callId == id { caller.suspectedSpam = seen.suspectedSpam }
        return caller
    }

    /// The open view's Link can hand the call over: Link's view of the call carries `transcribe`,
    /// as every Link with the hand-off sends (contract 4.14). An older Link's doesn't, and it
    /// answers Pick up with `404`: no button then.
    public var pickUpOffered: Bool { Self.handsOver(live.view) }

    /// Pick up works now: the assistant talks with the caller, its Link hands calls over and this
    /// phone has no call.
    public var canPickUp: Bool {
        enrolled && pickUpOffered && live.phase == .assistant && engine.call?.isLive != true
    }

    nonisolated static func handsOver(_ v: CallView?) -> Bool { v?.transcribe != nil }

    /// Pick up on the view: CallKit starts the call, Link hands it over, and the call screen
    /// takes over. Why it can't start shows on the view.
    public func pickUp() {
        guard let id = live.callId else { return }
        let known = live.view ?? assistantView.flatMap { $0.view.callId == id ? $0.view : nil }
        guard let v = known, Self.handsOver(v), LiveTranscriptRules.phase(of: v) == .assistant else { return }
        live.pickupError = engine.pickUp(v)
        log("pick up call=\(id)\(live.pickupError == nil ? "" : " refused here")")
    }

    public func setKeypad(_ value: String) {
        keypadNumber = value
        keypadError = nil
    }

    // MARK: Contacts, favourites, search

    /// Edit, add and remove favourites: off while the Link server can't be reached.
    public var favouritesEditable: Bool { favourites.editable && line.reachable != false }

    /// The favourites as tiles, named from this phone's contacts.
    public var favouriteTiles: [FavouriteTile] { FavouritesRules.tiles(favourites.numbers, names: contactNames) }

    /// Numbers called or texted, newest first, each once; worked out again only when the
    /// recents or the messages change.
    public var recentNumbers: [RecentNumber] {
        let entries = recents.entries
        let smsRevision = sms.revision
        if let c = recentNumbersCache, c.sms == smsRevision, c.entries == entries { return c.value }
        let value = ContactSearch.recentNumbers(history: entries, messages: sms.messages)
        recentNumbersCache = (entries, smsRevision, value)
        return value
    }

    /// Recents' list as it shows (calls folded, named from the contacts, searched for
    /// `query`), kept while nothing it comes from changes: a keystroke in another screen or
    /// a second ticking by doesn't work out 200 calls again.
    public func recentsSections(
        selfDeviceId: String?, seenUpTo: Date?, calendar: RecentsCalendar, missedOnly: Bool, query: String
    ) -> [RecentsSection] {
        let names = contactNames
        let key = RecentsSectionsKey(
            entries: recents.entries, selfDeviceId: selfDeviceId, seenUpTo: seenUpTo, day: calendar.key, missedOnly: missedOnly,
            names: names.revision, query: query
        )
        if let c = recentsSectionsCache, c.key == key { return c.value }
        let sections = RecentsRules.sections(
            key.entries, selfDeviceId: selfDeviceId, seenUpTo: seenUpTo, calendar: calendar, missedOnly: missedOnly, names: names, fold: true
        )
        let value = RecentsRules.search(sections, query)
        recentsSectionsCache = (key, value)
        return value
    }

    /// Contacts' search: favourites, contacts A–Z, then other numbers from Recents and
    /// Messages, newest first; one row per contact.
    public func search(_ query: String) -> [ContactResult] {
        ContactSearch.search(query, favourites: favourites.numbers, names: contactNames, recent: recentNumbers)
    }

    /// The keypad's suggestions for the digits typed: from two digits, at most `limit`
    /// numbers, in search's order.
    public func keypadSuggestions(_ input: String, limit: Int = 3) -> [ContactResult] {
        guard input.filter({ $0.isASCII && $0.isNumber }).count >= 2 else { return [] }
        return ContactSearch.search(
            input, favourites: favourites.numbers, names: contactNames, recent: recentNumbers, byName: false, perNumber: true, limit: limit
        )
    }

    /// New message's "To": contacts by name or number, one row per number.
    public func recipientSuggestions(_ query: String, limit: Int = 8) -> [ContactResult] {
        ContactSearch.search(query, favourites: favourites.numbers, names: contactNames, recent: recentNumbers, perNumber: true, limit: limit)
    }

    /// Add favourite's "Suggested": the five numbers called and texted most in 30 days.
    public func suggestedFavourites() -> [SuggestedFavourite] {
        FavouritesRules.suggested(history: recents.entries, messages: sms.messages, favourites: favourites.numbers, now: now())
    }

    /// Adds a number to the favourites, or takes it off; nil, or why it can't.
    @discardableResult
    public func toggleFavourite(_ number: String) -> String? {
        if let favourite = favourites.favourite(for: number) { return favourites.change(.remove(favourite)) }
        return favourites.change(.add(number))
    }

    /// A person page: the contact (by id, or the contact a number belongs to now, such as
    /// one just created from it), or the number alone. Nil for a contact that's gone.
    public func person(_ ref: PersonRef, calendar: RecentsCalendar) -> PersonInfo? {
        PersonRules.info(
            ref, names: contactNames, favourites: favourites.numbers, history: recents.entries, messages: sms.messages,
            selfDeviceId: credentials?.deviceId, calendar: calendar
        )
    }

    // MARK: Alert pushes (contract 5.2)

    /// An alert push arrived while Link is on screen: show its banner unless the text is
    /// for the conversation open right now. Messages loads a text it doesn't have yet (the
    /// event stream has usually brought it already) in the background; iOS waits for this
    /// answer, so it never waits on more than one message for `bannerWait`.
    public func alertArrived(_ push: AlertPush) async -> AlertPush.Presentation {
        switch push {
        case .sms(let id):
            guard enrolled else { return .show }
            var peer = id.flatMap(sms.peer(ofMessage:))
            // Messages loads a text it doesn't have yet, in the background.
            if peer == nil { spawn { await self.sms.reload() } }
            guard sms.openPeer != nil, let id else { return .show }
            // A conversation is open: only that message is fetched, briefly (or the reload
            // brought it meanwhile); without an answer in time the banner shows.
            if peer == nil { peer = await sms.fetch(id, timeout: bannerWait) ?? sms.peer(ofMessage: id) }
            // The conversation open now: one may have been left or opened meanwhile.
            guard let open = sms.openPeer else { return .show }
            return peer == open ? .hide : .show
        case .line:
            if enrolled { spawn { await self.refreshDevice() } }
            return .show
        case .gateway:
            // This Pixel, if it was read, follows a change made elsewhere.
            if enrolled { pixel.changed() }
            return .show
        case .assistantMessage:
            // The message is read in Recents: the list comes again with it.
            if enrolled { spawn { await self.refreshRecents() } }
            return .show
        case .assistantAnswered(let callId):
            // Not over the call's own view, and not for a call this phone saw end (contract 5.7).
            if live.callId == callId { return .hide }
            if assistantView?.view.callId != callId, assistantGone?.callId == callId { return .hide }
            return .show
        case .server(let change):
            // The system shows the server's words. A phones notice may be about this phone
            // (disabled or removed elsewhere): its own state is read again, and the list if
            // it's open. Any other is read as a settings change (quiet hours for the chip).
            guard enrolled else { return .show }
            if change.aboutPhones {
                spawn { await self.refreshDevice() }
                phones.changed()
            } else {
                if change.aboutAI { aiStatus.reloadSoon() }
                spawn { await self.settings.reload() }
            }
            return .show
        }
    }

    /// The person tapped an alert notification: a text opens Messages (its conversation
    /// once it's loaded), a line alert opens Settings, a Gateway notice just opens Link, a
    /// settings notice opens Link and reads the settings again, a phones notice opens
    /// Settings (where Phones is) and reads this phone's state again, and the assistant's
    /// message opens its call's detail (Recents is read again for the message).
    public func alertOpened(_ push: AlertPush) async {
        guard enrolled else { return }
        switch push {
        case .sms(let id):
            let known = id.flatMap(sms.peer(ofMessage:))
            route = .messages(peer: known)
            await sms.reload()
            // Only a text that wasn't loaded yet routes again, to its conversation: a known
            // one went there already, and the person may have moved on since.
            if known == nil, let id, let peer = sms.peer(ofMessage: id) { route = .messages(peer: peer) }
        case .line:
            route = .settings
            await refreshDevice()
        case .gateway:
            pixel.changed()
        case .assistantMessage(let callId):
            route = .call(callId: callId)
            await refreshRecents()
        case .assistantAnswered(let callId):
            // The call's view: what is said, and Pick up; it says so when the call is over.
            route = .assistantCall(callId: callId)
        case .server(let change):
            if change.aboutPhones {
                route = .settings
                phones.changed()
                await refreshDevice()
            } else {
                if change.aboutAI { route = .linkAI }
                await settings.reload()
            }
        }
    }

    /// A `whatsapp.received` alert while Link is on screen: what changed is read; the banner
    /// shows unless that chat is open. It never rings and names no one: its words are fixed.
    /// None shows while this phone can't use Link's WhatsApp (disabled, not the enrolled
    /// server's key) or WhatsApp isn't linked: it would be about a session that is over.
    public func whatsappAlertArrived(_ push: WhatsAppAlertPush) async -> AlertPush.Presentation {
        guard enrolled, !whatsapp.suspended, !whatsapp.absent else { return .hide }
        guard whatsapp.shown else {
            // Not read yet (or a server that had no WhatsApp): it is read now.
            spawn { await self.whatsapp.refresh() }
            return .show
        }
        guard whatsapp.connection.linked else { return .hide }
        whatsapp.catchUp()
        return whatsapp.openChatId == push.chatId ? .hide : .show
    }

    /// The person tapped a WhatsApp alert: its chat, read by its id when it isn't one Link
    /// listed yet (an older chat); Messages' WhatsApp lane only when Link has no such chat.
    public func whatsappAlertOpened(_ push: WhatsAppAlertPush) async {
        guard enrolled, !whatsapp.suspended else { return }
        let session = whatsapp.session
        if whatsapp.chats[push.chatId] == nil, !whatsapp.canRead { await whatsapp.refresh() }
        guard enrolled, session == whatsapp.session else { return }
        let known = await whatsapp.fetchChat(push.chatId)
        guard enrolled, session == whatsapp.session else { return }
        route = .whatsapp(chatId: known ? push.chatId : nil)
        whatsapp.catchUp()
    }

    /// The screens went where `route` said.
    public func routeHandled() {
        route = nil
    }

    // MARK: Sign-out

    public func askSignOut() { dialog = .signOut(busy: false) }

    public func signOut() {
        if case .signOut(busy: true) = dialog { return }
        dialog = .signOut(busy: true)
        spawn {
            switch await self.revokeAndErase() {
            case .done: self.dialog = nil
            case .offline(let id): self.dialog = .offline(deviceId: id)
            }
        }
    }

    /// Revokes on the server, then erases everything local; offline it changes nothing.
    public func revokeAndErase() async -> SignOutResult {
        guard let c = credentials, let api = api() else { return .done }
        do {
            try await api.revokeSelf()
        } catch let e as APIError {
            if e.httpStatus != 401 { return .offline(deviceId: c.deviceId) }
        } catch {
            return .offline(deviceId: c.deviceId)
        }
        eraseLocal(byServer: false)
        return .done
    }

    /// "Sign out on this phone only": the server keeps the device until the revoke command runs.
    public func signOutHere() {
        dialog = nil
        eraseLocal(byServer: false)
    }

    public func dismissDialog() {
        if case .signOut(busy: true) = dialog { return }
        dialog = nil
    }

    public func acknowledgeServerSignOut() {
        local.signedOutByServer = false
        signedOutByServer = false
    }

    private func eraseLocal(byServer: Bool) {
        let had = credentials != nil
        tokens.unregister()
        store.clear()
        cache.clear()
        recentsCached = false
        recentNumbersCache = nil
        recentsSectionsCache = nil
        streamReloadDeferred = false
        local.clearAccountState()
        local.signedOutByServer = byServer
        cachedAPI = nil
        credentials = nil
        signedOutByServer = byServer
        onboarded = false
        line = LineState()
        recents = RecentsState()
        // A read still on its way is about the phone that signed out.
        recentsShown = recentsReads
        sms.clear()
        favourites.clear()
        status.clear()
        settings.clear()
        phones.clear()
        pixel.clear()
        transcript.clear()
        vocabulary.clear()
        conversationSearch.clear()
        aiStatus.clear()
        live.clear()
        whatsapp.clear()
        assistantView = nil
        assistantGone = nil
        declineToAssistant = true
        keypadTranscribe = nil
        deletingCalls?.cancel()
        deletingCalls = nil
        deleteCallsAgain = false
        deletions.clear()
        contacts.clear()
        contactNames = .none
        contactsIndexed = false
        pushKeyAsked = false
        alertRenewed = false
        // A registration on its way doesn't send again for the next device.
        registerAgain = false
        engine.signedOut()
        engine.callerUnopened = false
        notices.clearMissed()
        route = nil
        dialog = nil
        pendingEnrollLink = nil
        pairing.reset()
        page = .welcome
        closeAddressChange()
        networkTimer?.cancel()
        networkTimer = nil
        chooseAfterCall = false
        lastChoiceAt = nil
        keypadNumber = ""
        keypadError = nil
        if had { log(byServer ? "signed out by the server" : "signed out") }
    }

    // MARK: Tasks

    @discardableResult
    private func spawn(_ work: @escaping @MainActor () async -> Void) -> Task<Void, Never> {
        let id = UUID()
        let task = Task { @MainActor [weak self] in
            await work()
            self?.tasks[id] = nil
        }
        tasks[id] = task
        return task
    }

    /// Waits for every request the model and the engine started (tests).
    public func settle() async {
        for _ in 0..<200 {
            await engine.settle()
            await sms.settle()
            await favourites.settle()
            await settings.settle()
            await phones.settle()
            await pixel.settle()
            await transcript.settle()
            await vocabulary.settle()
            await conversationSearch.settle()
            await aiStatus.settle()
            await live.settle()
            await whatsapp.settle()
            for _ in 0..<20 { await Task.yield() }
            var pending = Array(tasks.values)
            if let refreshTask { pending.append(refreshTask) }
            if let deletingCalls { pending.append(deletingCalls) }
            if pending.isEmpty { return }
            for t in pending { await t.value }
        }
    }
}

extension LinkModel: CallEngineListener {
    public func callFinished() {
        spawn { await self.refreshRecents() }
        reloadAfterDeferredStream()
        if chooseAfterCall {
            chooseAfterCall = false
            spawn { await self.chooseServer(.callEnded) }
        }
    }

    public func callConnected() {
        reloadAfterDeferredStream()
    }

    public func unauthorized() {
        if credentials != nil { eraseLocal(byServer: true) }
    }

    public func deviceChanged(_ device: DeviceView) {
        line.device = device
        line.disabled = !device.enabled
        line.reachable = true
        line.pinMismatch = false
        whatsappAccess(enabled: device.enabled)
        checkAlertToken(device)
    }

    /// WhatsApp follows the device: disabled, nothing of it shows or stays; enabled again,
    /// it is read again.
    private func whatsappAccess(enabled: Bool) {
        if !enabled {
            whatsapp.suspend()
        } else if whatsapp.suspended {
            spawn { await self.whatsapp.refresh() }
        }
    }

    public func reachabilityChanged(_ reachable: Bool) {
        line.reachable = reachable
        if reachable {
            line.pinMismatch = false
        } else {
            // The event stream, a poll or a call request can't reach the address in use.
            spawn { await self.chooseServer(.unreachable) }
        }
    }

    public func pinMismatch() {
        line.reachable = false
        line.pinMismatch = true
        line.checking = false
        // Not the enrolled server's key: nothing it answered about WhatsApp stays on screen.
        whatsapp.suspend()
    }

    public func smsChanged(_ message: SMSMessage) {
        guard enrolled else { return }
        sms.apply(message)
    }

    public func streamConnected() {
        guard enrolled else { return }
        // An open transcript that isn't settled yet: its event may have been missed.
        transcript.streamConnected()
        // The call the assistant has, open: what was said meanwhile.
        live.streamConnected()
        // A call being set up (often the reason the stream connected, for a VoIP push) goes
        // first: the reload waits until it connects or ends.
        if let call = engine.call, call.isLive, call.phase != .connected {
            streamReloadDeferred = true
            return
        }
        // Events sent while it was down are not replayed: Messages reads the whole inbox
        // again, so texts deleted meanwhile go too.
        sms.reloadSoon(resync: true)
        favourites.reloadSoon()
        settings.reloadSoon()
        whatsapp.streamConnected()
    }

    private func reloadAfterDeferredStream() {
        guard streamReloadDeferred else { return }
        streamReloadDeferred = false
        guard enrolled else { return }
        sms.reloadSoon(resync: true)
        favourites.reloadSoon()
        settings.reloadSoon()
        whatsapp.streamConnected()
    }

    /// A `whatsapp` event: ids to catch up on, a status, or typing. Never a call's business.
    public func whatsappChanged(_ event: WhatsAppEvent) {
        guard enrolled else { return }
        whatsapp.apply(event)
    }

    public func favouritesChanged(version: Int64) {
        guard enrolled else { return }
        favourites.changed(version: version)
    }

    /// The settings changed on some phone (this one too): read again unless this is the
    /// version this phone has.
    public func settingsChanged(version: Int64) {
        guard enrolled else { return }
        settings.changed(version: version)
    }

    /// Calls or texts deleted on some phone (this one too): dropped here at once.
    public func deleted(_ event: DeletedEvent) {
        guard enrolled else { return }
        switch event.kindValue {
        case .history:
            removeCalls(Set(event.ids))
            // A load that was already on its way can't bring them back.
            deletions.settleCalls(event.ids)
            transcript.deleted(event.ids)
        case .sms:
            sms.removed(event.ids)
        case .unknown:
            break
        }
    }

    /// A call's transcript changed state on Link: its Recents mark moves at once (the cache
    /// keeps the state word only, never text), and an open detail of that call reads it again.
    /// A call Recents doesn't know yet (it just ended) brings the list again.
    public func transcriptChanged(_ event: TranscriptEvent) {
        guard enrolled else { return }
        if let i = recents.entries.firstIndex(where: { $0.callId == event.callId }) {
            if recents.entries[i].transcript != event.state {
                recents.entries[i].transcript = event.state
                cache.save(HistoryResponse(entries: recents.entries))
            }
        } else if !deletions.hides(call: event.callId) {
            spawn { await self.refreshRecents() }
        }
        transcript.changed(event)
    }

    /// What is said with the assistant: to its call's view while it is open.
    public func liveTranscriptChanged(_ event: LiveTranscriptEvent) {
        guard enrolled else { return }
        live.changed(event)
    }

    /// Calls the stream or a poll showed: the one the assistant has shows where calls are
    /// shown. `hello` (`all`) lists every active call, so a call missing from it is over. A
    /// call the assistant had that ended brings Recents again (its outcome and message).
    /// Versions only move forward, as for the engine's own call: a view not newer than the one
    /// shown, or than the one that took the bar away, changes nothing.
    public func callsSeen(_ views: [CallView], all: Bool) {
        guard enrolled else { return }
        live.seen(views, all: all)
        let at = now()
        if all {
            let hadId = assistantView?.view.callId
            if let v = views.first(where: { Self.assistantHas($0) && !assistantStale($0) }) {
                show(v, at: at)
            } else if let had = assistantView, let v = views.first(where: { $0.callId == had.view.callId }), assistantStale(v) {
                assistantView?.seenAt = at
            } else {
                hideAssistant(version: views.first(where: { $0.callId == hadId })?.version)
            }
            if let hadId, assistantView?.view.callId != hadId { spawn { await self.refreshRecents() } }
            return
        }
        for v in views where !assistantStale(v) {
            if Self.assistantHas(v) {
                show(v, at: at)
            } else if assistantView?.view.callId == v.callId {
                hideAssistant(version: v.version)
                if v.stateValue == .ended { spawn { await self.refreshRecents() } }
            }
        }
    }

    private func show(_ v: CallView, at: Date) {
        assistantView = (view: v, seenAt: at)
    }

    /// Hides the bar; [version]: the view that took it away, else the one it showed.
    private func hideAssistant(version: Int64?) {
        guard let had = assistantView else { return }
        assistantGone = (callId: had.view.callId, version: max(version ?? had.view.version, had.view.version))
        assistantView = nil
    }

    private func assistantStale(_ v: CallView) -> Bool {
        if let cur = assistantView, cur.view.callId == v.callId, v.version <= cur.view.version { return true }
        if let gone = assistantGone, gone.callId == v.callId, v.version <= gone.version { return true }
        return false
    }

    /// The assistant is talking with the caller: not while it puts the caller through (the
    /// phones ring then), nor after.
    nonisolated static func assistantHas(_ v: CallView) -> Bool {
        v.directionValue == .inbound && v.stateValue == .assistant
    }

    /// Kept at once: the push may have launched Link in the background, and iOS can end it
    /// before the next refresh. Before the first unlock it can't be written yet;
    /// `reloadLocalState` keeps it then.
    public func callerDidntOpen() {
        local.pushKeyStale = true
    }
}

private extension APIError {
    /// A server error, too many requests or a paused phone: not a refusal of the request
    /// itself, so what it was for is tried again later.
    var isTransient: Bool { httpStatus >= 500 || httpStatus == 429 || code == "device_disabled" }
}
