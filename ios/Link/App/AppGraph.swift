import Foundation
import LinkKit
import LinkUI
import UIKit
import os

/// Everything the app is made of, built once at launch (`didFinishLaunching`): the model
/// with its real ports, CallKit, PushKit, Linphone and the platform for the screens.
@MainActor
final class AppGraph {
    let model: LinkModel
    let platform: IOSPlatform
    let tokens: PushKitTokens
    let callKit: CallKitSystem
    let sip: LinphoneSipEngine
    let notices: MissedCallNotices
    let contacts: ContactsDirectory
    let alerts: AlertNotifications
    /// The phone's network, for choosing the server's home network or Tailscale address.
    let network = NetworkWatch()
    private let recentsStore: FileRecentsStore
    private let favouritesStore: FileFavouritesStore

    /// False when a push launched Link before the first unlock since a restart: the local
    /// state is read again once that has happened.
    private var localStateRead: Bool
    /// The Keychain couldn't be read at launch; once it can, PushKit and the server are
    /// brought in line with what it holds.
    private var credentialsPending: Bool
    private var observers: [NSObjectProtocol] = []

    static var appVersion: String {
        let info = Bundle.main.infoDictionary
        let version = info?["CFBundleShortVersionString"] as? String ?? "0"
        let build = info?["CFBundleVersion"] as? String ?? "0"
        return "\(version) (\(build))"
    }

    static var isDebug: Bool {
        #if DEBUG
        true
        #else
        false
        #endif
    }

    init() {
        let unlocked = FirstUnlock.passed(protectedDataAvailable: UIApplication.shared.isProtectedDataAvailable)
        localStateRead = unlocked
        let version = Self.appVersion
        sip = LinphoneSipEngine(userAgentVersion: version, verbose: Self.isDebug)
        // CallKit before PushKit: a push can only be reported to a provider that exists.
        callKit = CallKitSystem()
        tokens = PushKitTokens(writable: {
            FirstUnlock.passed(protectedDataAvailable: UIApplication.shared.isProtectedDataAvailable)
        })
        notices = MissedCallNotices()
        contacts = ContactsDirectory()
        platform = IOSPlatform()
        let local = DefaultsLocalState(writable: {
            FirstUnlock.passed(protectedDataAvailable: UIApplication.shared.isProtectedDataAvailable)
        })
        let recentsStore = FileRecentsStore()
        let favouritesStore = FileFavouritesStore()
        self.recentsStore = recentsStore
        self.favouritesStore = favouritesStore
        model = LinkModel(
            store: KeychainCredentialStore(),
            local: local,
            cache: recentsStore,
            tokens: tokens,
            connector: URLSessionConnector(),
            sip: sip,
            system: callKit,
            notices: notices,
            clock: SystemClock(),
            contacts: contacts,
            favouritesStore: favouritesStore,
            deletedStore: FileDeletedStore(),
            whatsappOutbox: FileWhatsAppOutbox(),
            discovery: BonjourDiscovery(),
            appVersion: version,
            deviceName: { UIDevice.current.name },
            log: Log.linkKit
        )
        // The notification center's delegate, before didFinishLaunching returns.
        alerts = AlertNotifications(model: model)
        model.engine.onRingTiming = { push, ring, outcome, ms in
            let source = push ? "push" : "view"
            let result = String(describing: outcome)
            Log.call.log("ring_timing source=\(source, privacy: .public) ring=\(ring, privacy: .public) callkit=\(result, privacy: .public) elapsed_ms=\(ms, privacy: .public)")
        }
        callKit.engine = model.engine
        callKit.prepareAudio = { [sip] in sip.prepareAudioSession() }
        tokens.onPush = { [model] payload, received, completion in
            VoIPPushDelivery.deliver(payload, to: model, received: received, completion: completion)
        }
        platform.notificationsAnswered = { [tokens] in tokens.refreshAlerts() }
        // The server's address follows the network (contract 3.1): home network addresses first
        // on the home LAN, Tailscale ones elsewhere, chosen again when the network changes.
        model.onHomeNetwork = { [network] in network.onHomeNetwork($0) }
        network.onChange = { [model] in model.networkChanged() }
        network.start()
        // Settings › Phones: Face ID, Touch ID or the passcode first.
        model.phones.ownerCheck = { reason in await OwnerAuthentication.check(reason: reason) }
        // WhatsApp's settings, linking and unlinking: the same check.
        model.whatsapp.ownerCheck = { reason in await OwnerAuthentication.check(reason: reason) }
        // Signed out ("on this phone only" leaves the server's registration): no VoIP
        // pushes, so a call can't flash up and end on a phone that isn't enrolled.
        if model.enrolled || model.credentialsLocked { tokens.register() }
        credentialsPending = model.credentialsLocked
        Log.app.info("launched (enrolled \(self.model.enrolled, privacy: .public), first unlock \(unlocked ? "passed" : "pending", privacy: .public))")

        observers.append(NotificationCenter.default.addObserver(forName: UIApplication.protectedDataDidBecomeAvailableNotification, object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated { self?.protectedDataAvailable() }
        })
    }

    /// Link came to the foreground: the notification permission may have changed in
    /// Settings, and the phone may have been unlocked.
    func foreground() {
        protectedDataAvailable()
        tokens.refreshAlerts()
    }

    /// Link went to the background: finish queued cache writes before iOS suspends the process.
    func background() {
        recentsStore.flush()
        favouritesStore.flush()
    }

    /// The phone was unlocked (also run when Link comes to the foreground, in case the
    /// notification arrived while Link was suspended). LinkUI reads the Keychain again on
    /// the same notification and owns foregrounding; whichever reads it first, this
    /// finishes the job once.
    func protectedDataAvailable() {
        if !localStateRead, FirstUnlock.passed(protectedDataAvailable: UIApplication.shared.isProtectedDataAvailable) {
            localStateRead = true
            Log.app.info("first unlock: reading local state again")
            model.reloadLocalState()
        }
        guard credentialsPending else { return }
        if model.credentialsLocked { model.loadCredentials() }
        guard !model.credentialsLocked else { return }
        credentialsPending = false
        if model.enrolled {
            tokens.register()
            model.refresh()
        } else {
            tokens.unregister() // registered at launch while it couldn't tell
        }
    }
}
