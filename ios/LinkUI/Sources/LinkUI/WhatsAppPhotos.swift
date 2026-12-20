import ImageIO
import LinkKit
import Photos
import PhotosUI
import SwiftUI
import UIKit
import UniformTypeIdentifiers

// WhatsApp photos on the iPhone (docs/ios-app.md 8w): drawn from JPEGs the model holds in
// memory, decoded only after `WhatsAppPhotoRules` checked them and only as large as shown; a
// viewer that zooms, shares and saves to Photos; and the pickers (the library, several at
// once, and the camera) whose pictures are made small enough here and sent with a caption
// each. Nothing here writes a picture to the app's files: decoded images live in an in-memory
// cache that iOS empties under pressure, and a share hands the JPEG to the share sheet.

/// Decoding and re-encoding with ImageIO.
enum WhatsAppImages {
    /// Decoded pictures by message id and size: memory only.
    /// NSCache is thread-safe.
    nonisolated(unsafe) private static let cache: NSCache<NSString, UIImage> = {
        let c = NSCache<NSString, UIImage>()
        c.countLimit = 60
        c.totalCostLimit = 120 << 20
        return c
    }()

    /// Everything decoded goes (the session ended: sign-out, unlink, another account).
    static func forget() { cache.removeAllObjects() }

    /// The cache's key: the id and size asked for and the bytes themselves (their length and a
    /// hash of their start and end), so a picture is only ever served for the very JPEG it was
    /// decoded from, never another session's or an older version's under the same id.
    static func key(_ data: Data, maxPixel: Int, id: String) -> NSString {
        var h = Hasher()
        h.combine(data.count)
        // Every byte of both ends (Data's own hash looks at only a few).
        data.prefix(4096).withUnsafeBytes { h.combine(bytes: $0) }
        data.suffix(4096).withUnsafeBytes { h.combine(bytes: $0) }
        return "\(id):\(maxPixel):\(data.count):\(h.finalize())" as NSString
    }

    /// A JPEG Link checked, decoded no larger than `maxPixel` on its longer side. Nil for
    /// anything outside Link's limits: never decoded.
    static func image(_ data: Data, maxPixel: Int, id: String) -> UIImage? {
        let key = key(data, maxPixel: maxPixel, id: id)
        if let hit = cache.object(forKey: key) { return hit }
        guard WhatsAppPhotoRules.acceptable(data), let image = downsample(data, maxPixel: maxPixel) else { return nil }
        let cg = image.cgImage
        cache.setObject(image, forKey: key, cost: (cg?.bytesPerRow ?? 0) * (cg?.height ?? 0))
        return image
    }

    /// Any picture ImageIO reads (HEIC, JPEG, PNG), its orientation applied, no larger than
    /// `maxPixel`, without decoding it whole first.
    static func downsample(_ data: Data, maxPixel: Int) -> UIImage? {
        guard let cg = thumbnail(data, maxPixel: maxPixel) else { return nil }
        return UIImage(cgImage: cg)
    }

    static func thumbnail(_ data: Data, maxPixel: Int) -> CGImage? {
        guard let source = CGImageSourceCreateWithData(data as CFData, [kCGImageSourceShouldCache: false] as CFDictionary) else { return nil }
        let options: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceShouldCacheImmediately: true,
            kCGImageSourceThumbnailMaxPixelSize: maxPixel,
        ]
        return CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary)
    }

    /// A picked picture as it goes: a JPEG at most `WhatsAppPhotoRules.sendEdge` on its longer
    /// side and within Link's limits, without the original's metadata (no place, no camera).
    static func prepare(_ data: Data) -> Data? {
        guard let cg = thumbnail(data, maxPixel: WhatsAppPhotoRules.sendEdge) else { return nil }
        return encode(cg)
    }

    /// The camera's picture, its orientation applied, made small enough.
    static func prepare(_ image: UIImage) -> Data? {
        let longest = max(image.size.width * image.scale, image.size.height * image.scale)
        guard longest > 0 else { return nil }
        let factor = min(1, CGFloat(WhatsAppPhotoRules.sendEdge) / longest)
        let size = CGSize(width: (image.size.width * image.scale * factor).rounded(.down), height: (image.size.height * image.scale * factor).rounded(.down))
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        format.opaque = true
        let drawn = UIGraphicsImageRenderer(size: size, format: format).image { _ in image.draw(in: CGRect(origin: .zero, size: size)) }
        guard let cg = drawn.cgImage else { return nil }
        return encode(cg)
    }

    /// JPEG at falling quality until it fits Link's 2 MiB.
    static func encode(_ image: CGImage) -> Data? {
        for quality in [0.82, 0.7, 0.55, 0.4] {
            let out = NSMutableData()
            guard let dest = CGImageDestinationCreateWithData(out, UTType.jpeg.identifier as CFString, 1, nil) else { return nil }
            CGImageDestinationAddImage(dest, image, [kCGImageDestinationLossyCompressionQuality: quality] as CFDictionary)
            guard CGImageDestinationFinalize(dest) else { return nil }
            let data = out as Data
            if WhatsAppPhotoRules.acceptable(data) { return data }
        }
        return nil
    }

    /// The shape a photo's bubble takes before and after it's drawn.
    static func bubbleSize(_ data: Data?, width: CGFloat = 228) -> CGSize {
        guard let data, let size = WhatsAppPhotoRules.jpegSize(data), size.width > 0 else { return CGSize(width: width, height: 171) }
        let height = width * CGFloat(size.height) / CGFloat(size.width)
        return CGSize(width: width, height: min(304, max(120, height)))
    }
}

/// A photo in a bubble: drawn once it's here, a spinner while it comes, and a line when it
/// can't be shown. It asks for itself when it shows.
struct WhatsAppPhotoView: View {
    var photo: WhatsAppBubblePhoto
    var outgoing: Bool
    var onLoad: () -> Void
    var onOpen: () -> Void

    var body: some View {
        let size = WhatsAppImages.bubbleSize(photo.data)
        Group {
            switch photo.state {
            case .ready(let data):
                if let image = WhatsAppImages.image(data, maxPixel: 720, id: photo.id) {
                    Button(action: onOpen) {
                        Image(uiImage: image)
                            .resizable()
                            .scaledToFill()
                            .frame(width: size.width, height: size.height)
                            .clipped()
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(WhatsAppText.photo)
                    .accessibilityHint("Opens the photo")
                } else {
                    note(symbol: "photo", text: WhatsAppText.photoGone, size: size)
                }
            case .idle, .loading:
                ZStack {
                    Rectangle().fill(Color.secondary.opacity(0.12))
                    ProgressView()
                }
                .frame(width: size.width, height: size.height)
                .accessibilityLabel("Loading photo")
            case .failed:
                Button(action: onLoad) {
                    note(symbol: "arrow.clockwise", text: WhatsAppText.photoLoadFailed, size: size)
                }
                .buttonStyle(.plain)
            case .gone:
                note(symbol: "photo", text: WhatsAppText.photoGone, size: size)
            case .notKept:
                note(symbol: "photo", text: WhatsAppText.photoNotKept, size: CGSize(width: size.width, height: 96))
            }
        }
        .clipShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
        .onAppear { if photo.state == .idle { onLoad() } }
    }

    private func note(symbol: String, text: String, size: CGSize) -> some View {
        VStack(spacing: 8) {
            Image(systemName: symbol).font(.title2)
            Text(text).font(.caption).multilineTextAlignment(.center)
        }
        .padding(12)
        .frame(width: size.width, height: min(size.height, 150))
        .background(Color.secondary.opacity(0.12))
        .accessibilityElement(children: .combine)
    }
}

/// A JPEG for the share sheet, from memory.
struct SharedPhoto: Transferable {
    var data: Data

    static var transferRepresentation: some TransferRepresentation {
        DataRepresentation(exportedContentType: .jpeg) { $0.data }
            .suggestedFileName("Photo.jpg")
    }
}

/// A photo full screen: pinch or double-tap to zoom, Share and Save to Photos. When the photo
/// goes meanwhile (deleted, or Link no longer has it) it says so instead.
public struct WhatsAppPhotoViewer: View {
    var photo: WhatsAppBubblePhoto?
    var caption: String?
    var onClose: () -> Void
    @State private var note: String?
    @State private var saving = false

    @State private var controlsVisible: Bool
    @Environment(\.accessibilityVoiceOverEnabled) private var voiceOver

    public init(photo: WhatsAppBubblePhoto?, caption: String? = nil, controlsVisible: Bool = false, onClose: @escaping () -> Void = {}) {
        self.photo = photo
        self.caption = caption
        self.onClose = onClose
        _controlsVisible = State(initialValue: controlsVisible)
    }

    public var body: some View {
        let image = (photo?.data).flatMap { WhatsAppImages.image($0, maxPixel: WhatsAppPhotoRules.maxEdge, id: photo?.id ?? "") }
        let showControls = controlsVisible || voiceOver || image == nil
        ZStack {
            Color.black.ignoresSafeArea()
            if let image {
                ZoomableImage(image: image, onTap: { controlsVisible.toggle() }, onClose: onClose)
                    .ignoresSafeArea()
                    .accessibilityLabel(caption.map { "\(WhatsAppText.photo): \($0)" } ?? WhatsAppText.photo)
            } else {
                Label(photo == nil ? WhatsAppText.photoDeleted : WhatsAppText.photoGone, systemImage: "photo")
                    .font(.subheadline)
                    .foregroundStyle(.white.opacity(0.85))
                    .multilineTextAlignment(.center)
                    .padding(32)
            }
        }
        .overlay(alignment: .top) {
            if showControls {
                HStack(spacing: 12) {
                    Button("Done", action: onClose)
                    Spacer()
                    if let data = photo?.data {
                        ShareLink(
                            item: SharedPhoto(data: data),
                            preview: SharePreview(WhatsAppText.photo, image: Image(uiImage: WhatsAppImages.image(data, maxPixel: 300, id: photo?.id ?? "") ?? UIImage()))
                        ) {
                            Label(WhatsAppText.sharePhoto, systemImage: "square.and.arrow.up")
                        }
                        Button(WhatsAppText.savePhoto, systemImage: "square.and.arrow.down") { save(data) }
                            .disabled(saving)
                    }
                }
                .labelStyle(.iconOnly)
                .buttonStyle(.glass)
                .controlSize(.large)
                .padding()
            }
        }
        .overlay(alignment: .bottom) {
            if showControls && (note != nil || caption?.isEmpty == false) {
                VStack(spacing: 6) {
                    if let note {
                        Text(note).font(.footnote.weight(.medium))
                    }
                    if let caption, !caption.isEmpty {
                        MessageText(caption, linkColor: .white)
                            .font(.subheadline)
                            .lineLimit(4)
                            .frame(maxWidth: .infinity, alignment: .leading)
                    }
                }
                .foregroundStyle(.white)
                .padding()
                .background(.black.opacity(0.65))
            }
        }
        .environment(\.colorScheme, .dark)
        .tint(.white)
        .statusBarHidden(!showControls)
        .persistentSystemOverlays(showControls ? .automatic : .hidden)
        .accessibilityAction(.escape, onClose)
    }

    /// Adds it to Photos (add-only access: Link never reads the library).
    private func save(_ data: Data) {
        saving = true
        note = nil
        Task { @MainActor in
            let status = await PHPhotoLibrary.requestAuthorization(for: .addOnly)
            guard status == .authorized || status == .limited else {
                note = WhatsAppText.saveRefused
                saving = false
                return
            }
            do {
                try await PHPhotoLibrary.shared().performChanges {
                    PHAssetCreationRequest.forAsset().addResource(with: .photo, data: data, options: nil)
                }
                note = WhatsAppText.savedPhoto
            } catch {
                note = WhatsAppText.saveRefused
            }
            saving = false
        }
    }
}

/// UIKit's scroll view for pinch and double-tap zoom.
struct ZoomableImage: UIViewRepresentable {
    var image: UIImage
    var onTap: () -> Void
    var onClose: () -> Void

    func makeUIView(context: Context) -> ZoomView { ZoomView(image: image) }

    func updateUIView(_ view: ZoomView, context: Context) {
        view.onTap = onTap
        view.onClose = onClose
        if view.imageView.image !== image { view.set(image) }
    }

    final class ZoomView: UIScrollView, UIScrollViewDelegate {
        let imageView = UIImageView()
        var onTap: (() -> Void)?
        var onClose: (() -> Void)?
        private var laidOutFor: CGSize = .zero

        init(image: UIImage) {
            super.init(frame: .zero)
            delegate = self
            minimumZoomScale = 1
            maximumZoomScale = 5
            showsHorizontalScrollIndicator = false
            showsVerticalScrollIndicator = false
            contentInsetAdjustmentBehavior = .never
            backgroundColor = .black
            imageView.contentMode = .scaleAspectFit
            imageView.isUserInteractionEnabled = true
            addSubview(imageView)
            let double = UITapGestureRecognizer(target: self, action: #selector(doubleTapped(_:)))
            double.numberOfTapsRequired = 2
            addGestureRecognizer(double)
            let single = UITapGestureRecognizer(target: self, action: #selector(tapped))
            single.require(toFail: double)
            addGestureRecognizer(single)
            let dismiss = UISwipeGestureRecognizer(target: self, action: #selector(swipedDown))
            dismiss.direction = .down
            addGestureRecognizer(dismiss)
            set(image)
        }

        @available(*, unavailable)
        required init?(coder: NSCoder) { fatalError("init(coder:) is not used") }

        func set(_ image: UIImage) {
            imageView.image = image
            zoomScale = 1
            laidOutFor = .zero
            setNeedsLayout()
        }

        override func layoutSubviews() {
            super.layoutSubviews()
            if bounds.size != laidOutFor, zoomScale == 1 {
                laidOutFor = bounds.size
                imageView.frame = CGRect(origin: .zero, size: bounds.size)
                contentSize = bounds.size
            }
        }

        func viewForZooming(in scrollView: UIScrollView) -> UIView? { imageView }

        @objc private func tapped() { onTap?() }

        @objc private func swipedDown() {
            if zoomScale == minimumZoomScale { onClose?() }
        }

        @objc private func doubleTapped(_ tap: UITapGestureRecognizer) {
            if zoomScale > 1 {
                setZoomScale(1, animated: true)
            } else {
                let point = tap.location(in: imageView)
                let size = CGSize(width: bounds.width / 2.5, height: bounds.height / 2.5)
                zoom(to: CGRect(x: point.x - size.width / 2, y: point.y - size.height / 2, width: size.width, height: size.height), animated: true)
            }
        }
    }
}

/// The camera, for one photo.
struct CameraPicker: UIViewControllerRepresentable {
    var onPicked: (UIImage?) -> Void

    static var available: Bool { UIImagePickerController.isSourceTypeAvailable(.camera) }

    func makeUIViewController(context: Context) -> UIImagePickerController {
        let picker = UIImagePickerController()
        picker.sourceType = .camera
        picker.cameraCaptureMode = .photo
        picker.delegate = context.coordinator
        return picker
    }

    func updateUIViewController(_ controller: UIImagePickerController, context: Context) {}

    func makeCoordinator() -> Coordinator { Coordinator(onPicked: onPicked) }

    final class Coordinator: NSObject, UIImagePickerControllerDelegate, UINavigationControllerDelegate {
        let onPicked: (UIImage?) -> Void

        init(onPicked: @escaping (UIImage?) -> Void) { self.onPicked = onPicked }

        func imagePickerController(_ picker: UIImagePickerController, didFinishPickingMediaWithInfo info: [UIImagePickerController.InfoKey: Any]) {
            onPicked(info[.originalImage] as? UIImage)
        }

        func imagePickerControllerDidCancel(_ picker: UIImagePickerController) { onPicked(nil) }
    }
}

/// Photos picked to send, before they go: each with its own caption, one can be left out, and
/// nothing goes until Send.
public struct WhatsAppSendPhotosSheet: View {
    var to: String
    var onSend: ([WhatsAppPhotoDraft]) -> Void
    var onCancel: () -> Void
    @State private var drafts: [WhatsAppPhotoDraft]
    @State private var selected: String

    public init(to: String, drafts: [WhatsAppPhotoDraft], onSend: @escaping ([WhatsAppPhotoDraft]) -> Void = { _ in }, onCancel: @escaping () -> Void = {}) {
        self.to = to
        self.onSend = onSend
        self.onCancel = onCancel
        _drafts = State(initialValue: drafts)
        _selected = State(initialValue: drafts.first?.id ?? "")
    }

    private var index: Int? { drafts.firstIndex { $0.id == selected } ?? (drafts.isEmpty ? nil : 0) }

    private var problem: String? {
        for d in drafts {
            if case .problem(let p) = WhatsAppPhotoRules.caption(d.caption) { return WhatsAppText.textProblem(p) }
        }
        return nil
    }

    public var body: some View {
        NavigationStack {
            VStack(spacing: 12) {
                if let i = index {
                    let d = drafts[i]
                    ZStack {
                        Color.black
                        if let image = WhatsAppImages.image(d.jpeg, maxPixel: 1200, id: "draft:" + d.id) {
                            Image(uiImage: image).resizable().scaledToFit()
                        }
                    }
                    .clipShape(RoundedRectangle(cornerRadius: 16, style: .continuous))
                    .accessibilityLabel(drafts.count > 1 ? "Photo \(i + 1) of \(drafts.count)" : WhatsAppText.photo)
                    if drafts.count > 1 {
                        strip
                    }
                    TextField(WhatsAppText.captionPlaceholder, text: $drafts[i].caption, axis: .vertical)
                        .lineLimit(1...4)
                        .padding(.horizontal, 14)
                        .padding(.vertical, 10)
                        .background(LinkColor.surfaceContainerHigh, in: RoundedRectangle(cornerRadius: 20, style: .continuous))
                        .accessibilityLabel(WhatsAppText.captionPlaceholder)
                    if let problem {
                        Text(problem).font(.caption).foregroundStyle(LinkColor.error).frame(maxWidth: .infinity, alignment: .leading)
                    }
                    if drafts.count > 1 {
                        Text(WhatsAppText.photosEachAlone)
                            .font(.caption)
                            .foregroundStyle(LinkColor.onSurfaceVariant)
                            .frame(maxWidth: .infinity, alignment: .leading)
                    }
                }
            }
            .padding(16)
            .background(LinkColor.surfaceContainerLowest)
            .navigationTitle(to)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel", action: onCancel)
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button(WhatsAppText.sendPhotos(drafts.count)) { onSend(drafts) }
                        .fontWeight(.semibold)
                        .disabled(drafts.isEmpty || problem != nil)
                }
            }
        }
        .tint(LinkColor.primary)
    }

    private var strip: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 8) {
                ForEach(Array(drafts.enumerated()), id: \.element.id) { n, d in
                    Button {
                        selected = d.id
                    } label: {
                        Group {
                            if let image = WhatsAppImages.image(d.jpeg, maxPixel: 160, id: "draft:" + d.id) {
                                Image(uiImage: image).resizable().scaledToFill()
                            } else {
                                Color.secondary.opacity(0.2)
                            }
                        }
                        .frame(width: 56, height: 56)
                        .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
                        .overlay(
                            RoundedRectangle(cornerRadius: 10, style: .continuous)
                                .stroke(d.id == selected ? LinkColor.wa : .clear, lineWidth: 3)
                        )
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel("Photo \(n + 1)")
                    .accessibilityAddTraits(d.id == selected ? .isSelected : [])
                    .contextMenu {
                        Button("Leave out", systemImage: "minus.circle", role: .destructive) { remove(d.id) }
                    }
                    .overlay(alignment: .topTrailing) {
                        Button {
                            remove(d.id)
                        } label: {
                            Image(systemName: "xmark.circle.fill")
                                .symbolRenderingMode(.palette)
                                .foregroundStyle(.white, .black.opacity(0.6))
                        }
                        .buttonStyle(.plain)
                        .offset(x: 5, y: -5)
                        .accessibilityLabel("Leave out photo \(n + 1)")
                    }
                }
            }
            .padding(.vertical, 6)
            .padding(.horizontal, 2)
        }
    }

    private func remove(_ id: String) {
        guard drafts.count > 1 else { return }
        drafts.removeAll { $0.id == id }
        if selected == id { selected = drafts.first?.id ?? "" }
    }
}

/// Picked library items made ready to send, off the main thread, in the order picked.
enum WhatsAppPicking {
    /// The drafts, and whether any picked photo couldn't be used.
    static func load(_ items: [PhotosPickerItem]) async -> (drafts: [WhatsAppPhotoDraft], skipped: Bool) {
        var drafts: [WhatsAppPhotoDraft] = []
        var skipped = false
        for item in items.prefix(WhatsAppPhotoRules.maxPicked) {
            guard let data = try? await item.loadTransferable(type: Data.self) else {
                skipped = true
                continue
            }
            let jpeg = await Task.detached(priority: .userInitiated) { WhatsAppImages.prepare(data) }.value
            if let jpeg { drafts.append(WhatsAppPhotoDraft(jpeg: jpeg)) } else { skipped = true }
        }
        return (drafts, skipped || items.count > WhatsAppPhotoRules.maxPicked)
    }
}
