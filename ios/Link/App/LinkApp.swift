import LinkKit
import LinkUI
import SwiftUI
import UIKit

/// Builds the app graph in `didFinishLaunching`, so PushKit and CallKit exist before a
/// push that launched Link in the background is delivered (no scene connects then).
@MainActor
final class AppDelegate: NSObject, UIApplicationDelegate {
    private(set) lazy var graph = AppGraph()

    func application(_ application: UIApplication, didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil) -> Bool {
        _ = graph
        let center = NotificationCenter.default
        for name in [UIScene.willDeactivateNotification, UIScene.didEnterBackgroundNotification, UIScene.didActivateNotification] {
            center.addObserver(self, selector: #selector(sceneVisibilityChanged(_:)), name: name, object: nil)
        }
        return true
    }

    @objc private func sceneVisibilityChanged(_ note: Notification) {
        guard let scene = note.object as? UIWindowScene else { return }
        for window in scene.windows where window.windowLevel == .normal {
            SnapshotCover.update(window, active: note.name == UIScene.didActivateNotification)
        }
    }

    /// The APNs device token for alert pushes (texts and line alerts).
    func application(_ application: UIApplication, didRegisterForRemoteNotificationsWithDeviceToken deviceToken: Data) {
        graph.tokens.alertTokenReceived(deviceToken)
    }

    func application(_ application: UIApplication, didFailToRegisterForRemoteNotificationsWithError error: Error) {
        Log.push.error("no alert token: \(error.localizedDescription, privacy: .public)")
        graph.tokens.alertTokenFailed()
    }
}

/// Cover the whole window before the system takes its app switcher snapshot.
/// A SwiftUI overlay on the root view alone would leave presented sheets visible.
@MainActor
final class SnapshotCover: UIView {
    static func update(_ window: UIWindow, active: Bool) {
        let current = window.subviews.compactMap { $0 as? SnapshotCover }.first
        if active {
            current?.removeFromSuperview()
        } else if let current {
            window.bringSubviewToFront(current)
        } else if !window.isHidden {
            let cover = SnapshotCover(frame: window.bounds)
            cover.backgroundColor = .systemBackground
            cover.autoresizingMask = [.flexibleWidth, .flexibleHeight]
            cover.isOpaque = true
            window.addSubview(cover)
        }
    }
}

@main
struct LinkApp: App {
    @UIApplicationDelegateAdaptor(AppDelegate.self) private var delegate
    @Environment(\.scenePhase) private var phase

    var body: some Scene {
        // LinkRootView handles enrollment links and foregrounding itself.
        WindowGroup {
            LinkRootView(model: delegate.graph.model, platform: delegate.graph.platform)
        }
        .onChange(of: phase, initial: true) { _, new in
            if new == .active { delegate.graph.foreground() }
            if new == .background { delegate.graph.background() }
        }
    }
}
