import Foundation
import LinkKit
import PushKit
import UIKit

/// PushKit: the VoIP token for the call service, and every VoIP push to the call engine.
/// Also the APNs device token for alert pushes (texts and line alerts), which the call
/// service gets with the VoIP token in every registration.
///
/// The registry is created at launch (PushKit delivers a push that launched the app only
/// to a registry that exists by the end of `didFinishLaunching`) and delivers on the main
/// queue, so every delegate call runs on the main actor.
///
/// The alert token: iOS gives it some time after `registerForRemoteNotifications`, often
/// after PushKit's VoIP token, and a registration replaces the previous one. So the last
/// token iOS gave is kept in UserDefaults (it isn't a secret) and sent while a fresh one
/// is on its way at the next launch. What is kept follows the state: no token once
/// notifications are off, the token was refused (asked for again) or Link signed out.
@MainActor
final class PushKitTokens: NSObject, VoIPTokens, PKPushRegistryDelegate {
    /// What Link asks of iOS for alert pushes: the system in the app, a recording in tests.
    struct RemoteNotifications {
        var allowed: @MainActor () async -> Bool
        var register: @MainActor () -> Void
        var unregister: @MainActor () -> Void

        static var system: RemoteNotifications {
            RemoteNotifications(
                allowed: { await IOSPlatform.notificationState() == .granted },
                register: { UIApplication.shared.registerForRemoteNotifications() },
                unregister: { UIApplication.shared.unregisterForRemoteNotifications() }
            )
        }
    }

    static let lastAlertTokenKey = "link.alertToken"

    private(set) var token: String?
    var onChange: (@MainActor (String?) -> Void)?
    /// Receives each push. It must report the push to CallKit before it returns.
    var onPush: (@MainActor (_ payload: [AnyHashable: Any], _ received: ContinuousClock.Instant, _ completion: @escaping @MainActor () -> Void) -> Void)?

    private let registry: PKPushRegistry?
    private let remote: RemoteNotifications
    private let defaults: UserDefaults
    private let writable: @MainActor () -> Bool
    /// `.pending` carries no token here: `alert` reads the last one from UserDefaults, which
    /// can only be read after the first unlock since a restart. Each change since launch
    /// keeps what a registration would send in UserDefaults too, so a `.pending` set here
    /// (asked again, signed out) reads as no token.
    private var alertState = AlertTokenState.pending(last: nil) {
        didSet {
            guard writable() else { return }
            if let hex = alertState.sent { defaults.set(hex, forKey: Self.lastAlertTokenKey) } else { defaults.removeObject(forKey: Self.lastAlertTokenKey) }
        }
    }
    /// Enrolled: alert pushes are wanted.
    private var alertsWanted = false
    /// `registerForRemoteNotifications` was called since launch (or since notifications
    /// were turned back on, or the token was asked for again).
    private var alertsRequested = false

    /// - Parameters:
    ///   - writable: false before the first unlock since a restart (UserDefaults reads as
    ///     empty then, and isn't written).
    ///   - voip: false in tests of the alert token, which need no PushKit registry.
    init(remote: RemoteNotifications = .system, defaults: UserDefaults = .standard, writable: @escaping @MainActor () -> Bool = { true }, voip: Bool = true) {
        registry = voip ? PKPushRegistry(queue: .main) : nil
        self.remote = remote
        self.defaults = defaults
        self.writable = writable
        super.init()
        registry?.delegate = self
    }

    /// Xcode debug builds get sandbox tokens; TestFlight and App Store builds production ones.
    var environment: APNsEnvironment {
        #if DEBUG
        .sandbox
        #else
        .production
        #endif
    }

    var alert: AlertTokenState {
        if case .pending = alertState { return .pending(last: defaults.string(forKey: Self.lastAlertTokenKey)) }
        return alertState
    }

    func register() {
        registry?.desiredPushTypes = [.voIP]
        alertsWanted = true
        refreshAlerts()
    }

    /// Sign-out: no VoIP pushes, and no alert pushes either (the server may still send
    /// "New message" and line alerts to the token, as after "Sign out on this phone only").
    /// The next `register()` asks iOS for a token again.
    func unregister() {
        registry?.desiredPushTypes = []
        alertsWanted = false
        alertsRequested = false
        remote.unregister()
        alertState = .pending(last: nil)
        if token != nil {
            token = nil
            onChange?(nil)
        }
    }

    /// Asks iOS for the alert token while notifications are allowed (launch, foreground,
    /// after the permission was answered) and drops it when they aren't: the next
    /// registration then leaves it out and the server stops the alerts.
    func refreshAlerts() {
        guard alertsWanted else { return }
        Task {
            let allowed = await remote.allowed()
            guard alertsWanted else { return }
            if allowed {
                if alertState == .off { alertState = .pending(last: nil) }
                guard !alertsRequested else { return }
                alertsRequested = true
                remote.register()
            } else {
                alertsRequested = false
                alertChanged(.off)
            }
        }
    }

    /// The server dropped the alert token (APNs refused it): iOS is asked again rather than
    /// the same token sent again, and until it answers no token is sent (the kept one is
    /// forgotten). The answer is registered even when it is the same token.
    func renewAlertToken() {
        guard alertsWanted, case .token = alertState else { return }
        Log.push.info("asking iOS for the alert token again")
        alertState = .pending(last: nil)
        alertsRequested = true
        remote.register()
    }

    /// `didRegisterForRemoteNotificationsWithDeviceToken`.
    func alertTokenReceived(_ data: Data) {
        // An answer to an earlier request after notifications were turned off stays off,
        // and isn't kept.
        guard alertsWanted, alertState != .off else { return }
        alertChanged(.token(Self.hex(data)))
    }

    /// `didFailToRegisterForRemoteNotificationsWithError`: tried again at the next
    /// foreground; the last token is sent meanwhile.
    func alertTokenFailed() {
        alertsRequested = false
    }

    private func alertChanged(_ new: AlertTokenState) {
        guard new != alertState else { return }
        alertState = new
        Log.push.info("alert token \(new == .off ? "dropped" : "received", privacy: .public)")
        // Registered again with the VoIP token (nothing to send without one).
        if token != nil { onChange?(token) }
    }

    nonisolated static func hex(_ data: Data) -> String {
        data.map { String(format: "%02x", $0) }.joined()
    }

    /// PushKit gave a VoIP token (or invalidated it: nil).
    func tokenChanged(_ new: String?) {
        guard new != token else { return }
        token = new
        Log.push.info("VoIP token \(new == nil ? "invalidated" : "updated", privacy: .public)")
        onChange?(new)
    }

    // MARK: PKPushRegistryDelegate (main queue)

    nonisolated func pushRegistry(_ registry: PKPushRegistry, didUpdate pushCredentials: PKPushCredentials, for type: PKPushType) {
        guard type == .voIP else { return }
        let hex = Self.hex(pushCredentials.token)
        MainActor.assumeIsolated { tokenChanged(hex) }
    }

    nonisolated func pushRegistry(_ registry: PKPushRegistry, didInvalidatePushTokenFor type: PKPushType) {
        guard type == .voIP else { return }
        MainActor.assumeIsolated { tokenChanged(nil) }
    }

    nonisolated func pushRegistry(_ registry: PKPushRegistry, didReceiveIncomingPushWith payload: PKPushPayload, for type: PKPushType, completion: @escaping () -> Void) {
        let received = ContinuousClock.now
        let dictionary = UncheckedSendable(payload.dictionaryPayload)
        let done = UncheckedSendable(completion)
        MainActor.assumeIsolated {
            guard let onPush else {
                // Can't happen (the app graph sets onPush before registering), and without
                // a CallKit report iOS would end the app; say so loudly.
                Log.push.fault("VoIP push before the call engine was ready")
                done.value()
                return
            }
            onPush(dictionary.value, received) { done.value() }
        }
    }
}

/// Hands a VoIP push to the call engine, which reports it to CallKit before returning
/// (PushKit's rule: a VoIP push that isn't reported gets the app terminated and, after
/// repeats, cut off from VoIP pushes).
@MainActor
enum VoIPPushDelivery {
    static func deliver(_ payload: [AnyHashable: Any], to model: LinkModel, received: ContinuousClock.Instant = .now, completion: @escaping @MainActor () -> Void) {
        // The first unlock may have happened since launch without the notification
        // reaching the app yet; one Keychain read settles it.
        if model.credentialsLocked { model.loadCredentials() }
        let parsed = VoIPPushParser.parse(stringKeys(payload))
        switch parsed {
        case .ok(let push): Log.push.info("VoIP push call=\(push.callId)")
        case .unusable(let uuid): Log.push.error("unusable VoIP push; reporting it as \(uuid.uuidString.lowercased())")
        }
        model.engine.receivePush(parsed, received: received, completion: completion)
    }

    nonisolated static func stringKeys(_ payload: [AnyHashable: Any]) -> [String: Any] {
        var out: [String: Any] = [:]
        for (key, value) in payload {
            if let k = key.base as? String { out[k] = value }
        }
        return out
    }
}

/// Carries a value the compiler can't prove sendable across an isolation boundary the
/// code knows is safe (a callback that always runs on the main queue).
struct UncheckedSendable<Value>: @unchecked Sendable {
    let value: Value
    init(_ value: Value) { self.value = value }
}
