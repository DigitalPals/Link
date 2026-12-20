import Foundation
import LinkKit
import LocalAuthentication

/// The check before Settings › Phones opens (docs/server-settings.md B): Face ID, Touch ID or
/// the phone's passcode (`deviceOwnerAuthentication`). It fails closed: a phone without a
/// passcode, or any answer but a pass, keeps Phones shut. Each check is a new context, so a
/// pass is never reused.
@MainActor
enum OwnerAuthentication {
    static func check(reason: String) async -> OwnerCheck {
        let context = LAContext()
        var error: NSError?
        guard context.canEvaluatePolicy(.deviceOwnerAuthentication, error: &error) else {
            Log.app.notice("phones check unavailable: \(error?.code ?? 0, privacy: .public)")
            return result(of: error)
        }
        do {
            return try await context.evaluatePolicy(.deviceOwnerAuthentication, localizedReason: reason) ? .passed : .failed
        } catch {
            return result(of: error as NSError)
        }
    }

    /// What iOS's refusal means for Phones.
    static func result(of error: NSError?) -> OwnerCheck {
        guard let error, error.domain == LAErrorDomain else { return .failed }
        switch LAError.Code(rawValue: error.code) {
        case .passcodeNotSet?: return .noScreenLock
        case .userCancel?, .appCancel?, .systemCancel?, .userFallback?: return .cancelled
        default: return .failed
        }
    }
}
