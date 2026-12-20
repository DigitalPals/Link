import AVFoundation
import SwiftUI
@preconcurrency import VisionKit

/// Reading the enrollment QR code with VisionKit's scanner. The camera permission is asked
/// for only here, when the person opens the scanner.
enum Scanner {
    static let cameraDenied = "Link isn't allowed to use the camera. Allow it in Settings, or enter the code by hand."

    enum Start: Equatable {
        case open
        /// The message for the Welcome screen.
        case failed(String?)
    }

    /// Asks for the camera if needed; says whether the scanner can open.
    @MainActor
    static func prepare() async -> Start {
        guard DataScannerViewController.isSupported else { return .failed(nil) }
        switch AVCaptureDevice.authorizationStatus(for: .video) {
        case .authorized:
            break
        case .notDetermined:
            guard await AVCaptureDevice.requestAccess(for: .video) else { return .failed(cameraDenied) }
        default:
            return .failed(cameraDenied)
        }
        return DataScannerViewController.isAvailable ? .open : .failed(nil)
    }
}

/// The full-screen scanner: the camera, a hint, and Cancel.
struct ScannerScreen: View {
    var onCode: (String) -> Void
    var onFail: () -> Void
    var onCancel: () -> Void

    var body: some View {
        ZStack {
            QRScannerView(onCode: onCode, onFail: onFail)
                .ignoresSafeArea()
            VStack {
                Text("Scan the code the Link server shows.")
                    .font(.subheadline.weight(.medium))
                    .padding(.horizontal, 16)
                    .padding(.vertical, 10)
                    .background(.regularMaterial, in: Capsule())
                    .padding(.top, 16)
                Spacer()
                Button("Cancel", action: onCancel)
                    .buttonStyle(.borderedProminent)
                    .buttonBorderShape(.capsule)
                    .controlSize(.large)
                    .padding(.bottom, 24)
            }
            .padding(.horizontal, 16)
        }
        .tint(LinkColor.primary)
        .background(Color.black.ignoresSafeArea())
    }
}

/// `DataScannerViewController` for QR codes; reports the first code it reads.
struct QRScannerView: UIViewControllerRepresentable {
    var onCode: (String) -> Void
    var onFail: () -> Void

    func makeUIViewController(context: Context) -> DataScannerViewController {
        let scanner = DataScannerViewController(
            recognizedDataTypes: [.barcode(symbologies: [.qr])],
            qualityLevel: .balanced,
            recognizesMultipleItems: false,
            isHighFrameRateTrackingEnabled: false,
            isPinchToZoomEnabled: true,
            isGuidanceEnabled: true,
            isHighlightingEnabled: true
        )
        scanner.delegate = context.coordinator
        return scanner
    }

    func updateUIViewController(_ scanner: DataScannerViewController, context: Context) {
        context.coordinator.onCode = onCode
        context.coordinator.onFail = onFail
        guard !context.coordinator.started else { return }
        context.coordinator.started = true
        // Scanning starts once the view is on screen.
        let coordinator = context.coordinator
        coordinator.startTask = Task { @MainActor in
            guard !Task.isCancelled else { return }
            do {
                try scanner.startScanning()
            } catch {
                if !Task.isCancelled { coordinator.fail() }
            }
        }
    }

    static func dismantleUIViewController(_ scanner: DataScannerViewController, coordinator: Coordinator) {
        coordinator.startTask?.cancel()
        coordinator.startTask = nil
        scanner.stopScanning()
    }

    func makeCoordinator() -> Coordinator { Coordinator(onCode: onCode, onFail: onFail) }

    @MainActor
    final class Coordinator: NSObject, DataScannerViewControllerDelegate {
        var onCode: (String) -> Void
        var onFail: () -> Void
        var started = false
        var startTask: Task<Void, Never>?
        private var done = false

        init(onCode: @escaping (String) -> Void, onFail: @escaping () -> Void) {
            self.onCode = onCode
            self.onFail = onFail
        }

        func fail() {
            guard !done else { return }
            done = true
            onFail()
        }

        func dataScanner(_ dataScanner: DataScannerViewController, didAdd addedItems: [RecognizedItem], allItems: [RecognizedItem]) {
            guard !done else { return }
            for item in addedItems {
                if case .barcode(let code) = item, let text = code.payloadStringValue, !text.isEmpty {
                    done = true
                    dataScanner.stopScanning()
                    onCode(text)
                    return
                }
            }
        }

        func dataScanner(_ dataScanner: DataScannerViewController, becameUnavailableWithError error: DataScannerViewController.ScanningUnavailable) {
            fail()
        }
    }
}
