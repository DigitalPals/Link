import LinkKit
import XCTest
@testable import Link

/// The alert token (texts and line alerts) in `PushKitTokens`, with iOS's side recorded: what
/// a registration carries while iOS hasn't answered, a token the server dropped, sign-out.
@MainActor
final class AlertTokenTests: XCTestCase {
    @MainActor
    final class Remote {
        var allowed = true
        var registers = 0
        var unregisters = 0
    }

    let data = Data((0..<32).map { UInt8($0) })
    var hex: String { PushKitTokens.hex(data) }

    func defaults(_ name: String = #function) -> UserDefaults {
        let suite = "link-tests.alert-token.\(name)"
        UserDefaults().removePersistentDomain(forName: suite)
        return UserDefaults(suiteName: suite)!
    }

    func tokens(_ remote: Remote, _ defaults: UserDefaults) -> PushKitTokens {
        PushKitTokens(
            remote: .init(allowed: { remote.allowed }, register: { remote.registers += 1 }, unregister: { remote.unregisters += 1 }),
            defaults: defaults,
            voip: false
        )
    }

    /// PushKit's VoIP token comes first and is registered at once; the token iOS gave last
    /// time goes with it, so the server doesn't unregister the alert token meanwhile.
    func testTheLastTokenIsSentUntilIOSAnswers() async {
        let remote = Remote()
        let defaults = defaults()
        let first = tokens(remote, defaults)
        var changes = 0
        first.onChange = { _ in changes += 1 }
        first.tokenChanged("7c1d2e3f")
        XCTAssertEqual(first.alert, .pending(last: nil))
        first.register()
        await waitUntil(2, "registerForRemoteNotifications") { remote.registers == 1 }
        first.alertTokenReceived(data)
        XCTAssertEqual(first.alert, .token(hex))
        XCTAssertEqual(changes, 2, "registered again with the alert token")

        // The next launch, before iOS answers.
        let next = tokens(remote, defaults)
        XCTAssertEqual(next.alert, .pending(last: hex))
        XCTAssertEqual(next.alert.sent, hex)
    }

    func testNotificationsOffLeaveTheTokenOut() async {
        let remote = Remote()
        remote.allowed = false
        let tokens = tokens(remote, defaults())
        tokens.register()
        await waitUntil(2, "notifications off") { tokens.alert == .off }
        XCTAssertNil(tokens.alert.sent)
        XCTAssertEqual(remote.registers, 0)
        // Turned on again in Settings: asked for at the next foreground.
        remote.allowed = true
        tokens.refreshAlerts()
        await waitUntil(2, "asked") { remote.registers == 1 }
    }

    /// Notifications turned off forget the kept token: the next launch doesn't send it
    /// while iOS hasn't answered, and a late answer to an earlier request isn't kept.
    func testNotificationsTurnedOffForgetTheToken() async {
        let remote = Remote()
        let defaults = defaults()
        let tokens = tokens(remote, defaults)
        tokens.register()
        await waitUntil(2, "asked") { remote.registers == 1 }
        tokens.alertTokenReceived(data)
        XCTAssertEqual(defaults.string(forKey: PushKitTokens.lastAlertTokenKey), hex)
        remote.allowed = false
        tokens.refreshAlerts()
        await waitUntil(2, "notifications off") { tokens.alert == .off }
        XCTAssertNil(defaults.string(forKey: PushKitTokens.lastAlertTokenKey))
        tokens.alertTokenReceived(data) // a late answer
        XCTAssertEqual(tokens.alert, .off)
        XCTAssertNil(defaults.string(forKey: PushKitTokens.lastAlertTokenKey))
        XCTAssertNil(self.tokens(remote, defaults).alert.sent, "the next launch sends none until iOS answers")
    }

    /// APNs refused the token and the server dropped it: iOS is asked again, and its answer
    /// is registered even when it is the same token.
    func testATokenTheServerDroppedIsAskedForAgain() async {
        let remote = Remote()
        let defaults = defaults()
        let tokens = tokens(remote, defaults)
        tokens.tokenChanged("7c1d2e3f")
        var changes = 0
        tokens.onChange = { _ in changes += 1 }
        tokens.register()
        await waitUntil(2, "asked") { remote.registers == 1 }
        tokens.alertTokenReceived(data)
        XCTAssertEqual(changes, 1)
        tokens.renewAlertToken()
        XCTAssertEqual(remote.registers, 2)
        XCTAssertEqual(tokens.alert, .pending(last: nil), "the refused token isn't sent again meanwhile")
        XCTAssertNil(defaults.string(forKey: PushKitTokens.lastAlertTokenKey), "nor at the next launch")
        tokens.alertTokenReceived(data)
        XCTAssertEqual(tokens.alert, .token(hex))
        XCTAssertEqual(changes, 2, "registered again with iOS's answer")
        XCTAssertEqual(defaults.string(forKey: PushKitTokens.lastAlertTokenKey), hex)
    }

    /// Sign-out stops alert pushes too ("New message" and line alerts would otherwise keep
    /// coming after "Sign out on this phone only"), and enrolling again asks iOS again.
    func testSignOutStopsAlertPushes() async {
        let remote = Remote()
        let defaults = defaults()
        let tokens = tokens(remote, defaults)
        tokens.register()
        await waitUntil(2, "asked") { remote.registers == 1 }
        tokens.alertTokenReceived(data)
        tokens.unregister()
        XCTAssertEqual(remote.unregisters, 1)
        XCTAssertEqual(tokens.alert, .pending(last: nil), "the old token is forgotten")
        XCTAssertNil(defaults.string(forKey: PushKitTokens.lastAlertTokenKey))
        tokens.alertTokenReceived(data) // a late answer to the old request
        XCTAssertEqual(tokens.alert, .pending(last: nil))
        tokens.register()
        await waitUntil(2, "asked again") { remote.registers == 2 }
    }
}
