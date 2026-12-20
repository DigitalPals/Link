import Foundation
import LinkKit
import UserNotifications

/// The notification center's delegate: APNs alert pushes (texts, line alerts, Gateway
/// notices, settings notices and the assistant's messages, contract 5.2) and Link's own missed-call notices. Set before
/// `didFinishLaunching` returns, so a tap that launched Link is delivered.
///
/// iOS shows an alert push's fixed text by itself while Link is in the background; this only
/// decides what happens while Link is on screen, and where a tap leads.
@MainActor
final class AlertNotifications: NSObject, UNUserNotificationCenterDelegate {
    private weak var model: LinkModel?

    init(model: LinkModel, center: UNUserNotificationCenter = .current()) {
        self.model = model
        super.init()
        center.delegate = self
    }

    /// What an alert push does while Link is on screen: the banner, unless the text is for
    /// the conversation that is open (decided within about 2 s, never waiting on a slow
    /// server). Link's missed-call notices go to the list only (its own call screen showed
    /// the end).
    nonisolated func userNotificationCenter(_ center: UNUserNotificationCenter, willPresent notification: UNNotification) async -> UNNotificationPresentationOptions {
        let payload = VoIPPushDelivery.stringKeys(notification.request.content.userInfo)
        // A new WhatsApp message (contract 5.8): only an opaque chat; never rings.
        if let whatsapp = WhatsAppAlertPush.parse(payload) {
            switch await arrived(whatsapp) {
            case .show: return [.banner, .list, .sound]
            case .hide: return []
            }
        }
        guard let push = AlertPush.parse(payload) else { return [.list] }
        switch await arrived(push) {
        case .show: return push.quiet ? [.banner, .list] : [.banner, .list, .sound]
        case .hide: return []
        }
    }

    /// A tapped notification: a text opens Messages, a line alert Settings, the assistant's
    /// message its call's detail; a Gateway or settings notice just opens Link (a settings
    /// notice reads the settings again).
    nonisolated func userNotificationCenter(_ center: UNUserNotificationCenter, didReceive response: UNNotificationResponse) async {
        guard response.actionIdentifier == UNNotificationDefaultActionIdentifier else { return }
        let payload = VoIPPushDelivery.stringKeys(response.notification.request.content.userInfo)
        if let whatsapp = WhatsAppAlertPush.parse(payload) {
            await opened(whatsapp)
            return
        }
        guard let push = AlertPush.parse(payload) else { return }
        await opened(push)
    }

    private func arrived(_ push: WhatsAppAlertPush) async -> AlertPush.Presentation {
        Log.push.info("alert push whatsapp.received while on screen")
        guard let model else { return .show }
        return await model.whatsappAlertArrived(push)
    }

    private func opened(_ push: WhatsAppAlertPush) {
        Log.push.info("alert push whatsapp.received opened")
        guard let model else { return }
        Task { await model.whatsappAlertOpened(push) }
    }

    private func arrived(_ push: AlertPush) async -> AlertPush.Presentation {
        Log.push.info("alert push \(Self.kind(push), privacy: .public) while on screen")
        guard let model else { return .show }
        return await model.alertArrived(push)
    }

    private func opened(_ push: AlertPush) {
        Log.push.info("alert push \(Self.kind(push), privacy: .public) opened")
        guard let model else { return }
        // Not awaited: iOS wants the answer quickly; the screens follow `model.route`.
        Task { await model.alertOpened(push) }
    }

    nonisolated static func kind(_ push: AlertPush) -> String {
        switch push {
        case .sms: "sms.received"
        case .line(let issue, let status): "line.status \(issue) \(status)"
        case .gateway(let change): "gateway.changed \(change.rawValue)"
        case .server(let change): "server.changed \(change.rawValue)"
        case .assistantMessage: "assistant.message"
        case .assistantAnswered: "assistant.answered"
        }
    }
}
