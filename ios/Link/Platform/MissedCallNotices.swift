import Foundation
import LinkKit
import UserNotifications

/// Missed-call notifications, posted locally. While Link is on screen they go to the list
/// only (`AlertNotifications`, the notification center's delegate).
@MainActor
final class MissedCallNotices: CallNotices {
    private let center: UNUserNotificationCenter

    init(center: UNUserNotificationCenter = .current()) {
        self.center = center
    }

    static func content(_ call: CallUi) -> UNMutableNotificationContent {
        let content = UNMutableNotificationContent()
        content.title = "Missed call"
        // The contact's name when the number is in Contacts, as the Phone app does; named
        // as the call screen named the call (`CallUi.callerTitle`).
        content.body = [call.knownCaller, call.end?.detail].compactMap { $0 }.joined(separator: " · ")
        content.threadIdentifier = "missed-calls"
        content.interruptionLevel = .active
        return content
    }

    func missed(_ call: CallUi) {
        let request = UNNotificationRequest(identifier: "missed-\(call.callId)", content: Self.content(call), trigger: nil)
        let id = call.callId
        center.add(request) { error in
            if let error { Log.call.notice("missed-call notification not posted call=\(id): \(error.localizedDescription, privacy: .public)") }
        }
    }

    func clearMissed() {
        let center = self.center
        center.getDeliveredNotifications { notifications in
            let ids = notifications
                .map { $0.request.identifier }
                .filter { $0.hasPrefix("missed-") }
            if !ids.isEmpty { center.removeDeliveredNotifications(withIdentifiers: ids) }
        }
    }
}
