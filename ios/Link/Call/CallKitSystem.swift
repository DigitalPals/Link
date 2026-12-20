import AVFoundation
import CallKit
import Foundation
import LinkKit
import UIKit

/// LinkKit's `CallSystem` over CallKit: one CXProvider for the app's life and a
/// CXCallController for the transactions the app's own buttons request.
///
/// The provider's delegate runs on the main queue. Each action goes to the call engine's
/// `perform…` method, so CallKit's screen, a headset button and the app's buttons all
/// run the same code.
@MainActor
final class CallKitSystem: NSObject, CallSystem, CXProviderDelegate {
    weak var engine: CallEngine?
    /// Sets the audio session up for a call (Linphone's `configureAudioSession`), before
    /// CallKit activates it.
    var prepareAudio: @MainActor () -> Void = {}

    let provider: CXProvider
    private let controller = CXCallController(queue: .main)

    init(iconTemplate: Data? = CallKitIcon.template()) {
        provider = CXProvider(configuration: Self.configuration(iconTemplate: iconTemplate))
        super.init()
        provider.setDelegate(self, queue: nil)
    }

    static func configuration(iconTemplate: Data?) -> CXProviderConfiguration {
        let c = CXProviderConfiguration()
        c.supportsVideo = false
        c.maximumCallGroups = 1
        c.maximumCallsPerCallGroup = 1
        // Generic only for a withheld caller picked up from the assistant (no number).
        c.supportedHandleTypes = [.phoneNumber, .generic]
        // The call service keeps the shared history (with the calls the other phone took);
        // the Phone app's recents would show a second, partial one.
        c.includesCallsInRecents = false
        c.iconTemplateImageData = iconTemplate
        return c
    }

    static func update(caller: String, handle: String?) -> CXCallUpdate {
        let u = CXCallUpdate()
        u.remoteHandle = handle.map { CXHandle(type: .phoneNumber, value: $0) }
        u.localizedCallerName = caller
        u.hasVideo = false
        u.supportsHolding = false
        u.supportsGrouping = false
        u.supportsUngrouping = false
        u.supportsDTMF = true
        return u
    }

    // MARK: CallSystem

    func reportIncoming(_ id: UUID, caller: String, handle: String?, completion: @escaping @MainActor (ReportOutcome) -> Void) {
        let done = UncheckedSendable(completion)
        provider.reportNewIncomingCall(with: id, update: Self.update(caller: caller, handle: handle)) { error in
            let outcome = CallKitMapping.outcome(error)
            if let error { Log.call.notice("CallKit didn't show call=\(id.uuidString.lowercased()): \(error.localizedDescription, privacy: .public)") }
            Self.onMain { done.value(outcome) }
        }
    }

    func update(_ id: UUID, caller: String, handle: String?) {
        provider.reportCall(with: id, updated: Self.update(caller: caller, handle: handle))
    }

    func reportEnded(_ id: UUID, reason: SystemEndReason) {
        provider.reportCall(with: id, endedAt: Date(), reason: CallKitMapping.reason(reason))
    }

    func reportOutgoingConnecting(_ id: UUID) {
        provider.reportOutgoingCall(with: id, startedConnectingAt: Date())
    }

    func reportOutgoingConnected(_ id: UUID) {
        provider.reportOutgoingCall(with: id, connectedAt: Date())
    }

    func requestStart(_ id: UUID, caller: String, handle: String?) async -> Bool {
        // A withheld caller picked up from the assistant has no number: a generic handle.
        let h = handle.map { CXHandle(type: .phoneNumber, value: $0) } ?? CXHandle(type: .generic, value: caller)
        let action = CXStartCallAction(call: id, handle: h)
        action.isVideo = false
        // The engine names the call once it knows the call is still on (`CallEngine`): CallKit
        // may have ended it meanwhile.
        return await request(action)
    }

    func requestAnswer(_ id: UUID) async -> Bool { await request(CXAnswerCallAction(call: id)) }
    func requestEnd(_ id: UUID) async -> Bool { await request(CXEndCallAction(call: id)) }
    func requestMute(_ id: UUID, muted: Bool) async -> Bool { await request(CXSetMutedCallAction(call: id, muted: muted)) }
    func requestDtmf(_ id: UUID, digits: String) async -> Bool {
        await request(CXPlayDTMFCallAction(call: id, digits: digits, type: .singleTone))
    }

    private func request(_ action: CXCallAction) async -> Bool {
        let name = String(describing: type(of: action))
        let transaction = UncheckedSendable(CXTransaction(action: action))
        return await withCheckedContinuation { continuation in
            controller.request(transaction.value) { error in
                if let error {
                    Log.call.notice("CallKit refused \(name, privacy: .public): \(error.localizedDescription, privacy: .public)")
                }
                continuation.resume(returning: error == nil)
            }
        }
    }

    /// Runs `work` on the main actor: at once when already on the main thread.
    nonisolated static func onMain(_ work: @escaping @MainActor () -> Void) {
        let box = UncheckedSendable(work)
        if Thread.isMainThread {
            MainActor.assumeIsolated { box.value() }
        } else {
            DispatchQueue.main.async { MainActor.assumeIsolated { box.value() } }
        }
    }

    // MARK: CXProviderDelegate (main queue)

    /// How long before CallKit's deadline an answer still on its way is resolved.
    static let answerMargin: TimeInterval = 1.5

    nonisolated func providerDidReset(_ provider: CXProvider) {
        MainActor.assumeIsolated {
            Log.call.notice("CallKit provider reset")
            engine?.systemReset()
        }
    }

    nonisolated func provider(_ provider: CXProvider, perform action: CXAnswerCallAction) {
        let box = UncheckedSendable(action)
        MainActor.assumeIsolated {
            guard let engine else { box.value.fail(); return }
            prepareAudio()
            let id = box.value.callUUID
            // The answer goes to the server first; the join INVITE is on its way when it is fulfilled.
            // CallKit gets its result before the action times out, whatever the network does: what
            // the engine does just before then (still answering: fulfilled; the answer then ends
            // the call itself if it fails).
            let deadline = box.value.timeoutDate.addingTimeInterval(-Self.answerMargin)
            engine.answerAction(id, deadline: deadline) { ok in
                if ok { box.value.fulfill() } else { box.value.fail() }
            }
        }
    }

    nonisolated func provider(_ provider: CXProvider, perform action: CXEndCallAction) {
        let box = UncheckedSendable(action)
        MainActor.assumeIsolated {
            engine?.performEnd(box.value.callUUID)
            box.value.fulfill()
        }
    }

    nonisolated func provider(_ provider: CXProvider, perform action: CXStartCallAction) {
        let box = UncheckedSendable(action)
        MainActor.assumeIsolated {
            guard let engine else { box.value.fail(); return }
            prepareAudio()
            if engine.performStart(box.value.callUUID) {
                box.value.fulfill(withDateStarted: Date())
            } else {
                box.value.fail()
            }
        }
    }

    nonisolated func provider(_ provider: CXProvider, perform action: CXSetMutedCallAction) {
        let box = UncheckedSendable(action)
        MainActor.assumeIsolated {
            engine?.performMute(box.value.callUUID, muted: box.value.isMuted)
            box.value.fulfill()
        }
    }

    nonisolated func provider(_ provider: CXProvider, perform action: CXPlayDTMFCallAction) {
        let box = UncheckedSendable(action)
        MainActor.assumeIsolated {
            engine?.performDtmf(box.value.callUUID, digits: box.value.digits)
            box.value.fulfill()
        }
    }

    nonisolated func provider(_ provider: CXProvider, perform action: CXSetHeldCallAction) {
        // One call at a time and no holding (supportsHolding is false).
        action.fail()
    }

    nonisolated func provider(_ provider: CXProvider, timedOutPerforming action: CXAction) {
        let name = String(describing: type(of: action))
        Log.call.error("CallKit timed out waiting for \(name, privacy: .public)")
    }

    nonisolated func provider(_ provider: CXProvider, didActivate audioSession: AVAudioSession) {
        MainActor.assumeIsolated {
            Log.call.info("audio session activated")
            engine?.audioSession(active: true)
        }
    }

    nonisolated func provider(_ provider: CXProvider, didDeactivate audioSession: AVAudioSession) {
        MainActor.assumeIsolated {
            Log.call.info("audio session deactivated")
            engine?.audioSession(active: false)
        }
    }
}

/// LinkKit's reasons and outcomes to CallKit's and back.
enum CallKitMapping {
    static func reason(_ reason: SystemEndReason) -> CXCallEndedReason {
        switch reason {
        case .failed: .failed
        case .remoteEnded: .remoteEnded
        case .unanswered: .unanswered
        case .answeredElsewhere: .answeredElsewhere
        case .declinedElsewhere: .declinedElsewhere
        }
    }

    /// What `reportNewIncomingCall`'s error means for the engine.
    static func outcome(_ error: Error?) -> ReportOutcome {
        guard let error else { return .shown }
        let ns = error as NSError
        guard ns.domain == CXErrorDomainIncomingCall else { return .refused }
        switch CXErrorCodeIncomingCallError.Code(rawValue: ns.code) {
        case .callUUIDAlreadyExists: return .alreadyExists
        case .filteredByDoNotDisturb: return .doNotDisturb
        case .filteredByBlockList: return .blocked
        default: return .refused
        }
    }
}

/// The small monochrome mark on CallKit's screen: the app icon's link mark
/// (`CallKitIcon` in the asset catalog, vector), drawn at 40 pt.
enum CallKitIcon {
    @MainActor
    static func template() -> Data? {
        guard let image = UIImage(named: "CallKitIcon") else { return nil }
        let size = CGSize(width: 40, height: 40)
        let format = UIGraphicsImageRendererFormat()
        format.scale = 3
        format.opaque = false
        return UIGraphicsImageRenderer(size: size, format: format).pngData { _ in
            image.withRenderingMode(.alwaysOriginal).draw(in: CGRect(origin: .zero, size: size))
        }
    }
}
