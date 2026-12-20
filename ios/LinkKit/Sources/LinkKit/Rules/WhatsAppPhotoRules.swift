import Foundation

// WhatsApp photos and reply suggestions (contract 4.20, contract/whatsapp_media.go): the
// limits Link keeps, checked here before a photo is decoded or sent, and the replies Link
// suggests cleaned up before they show. Plain Swift, so it runs on Linux too; the drawing and
// re-encoding are LinkUI's. Nothing here logs a picture, a caption or a reply.

public enum WhatsAppPhotoRules {
    /// A photo's JPEG, either way (contract.MaxWhatsAppPhotoBytes).
    public static let maxBytes = 2 << 20
    /// A side of a photo Link takes or gives.
    public static let maxEdge = 4096
    /// Width × height.
    public static let maxPixels = 12_000_000
    /// This phone makes what it sends at most this long on its longer side.
    public static let sendEdge = 2048
    /// Photos picked at once; each goes as its own message.
    public static let maxPicked = 10

    /// The width and height in a JPEG's frame header, read without decoding the picture; nil
    /// for anything that isn't a JPEG with one.
    public static func jpegSize(_ data: Data) -> (width: Int, height: Int)? {
        let b = [UInt8](data.prefix(256 * 1024))
        guard b.count > 4, b[0] == 0xFF, b[1] == 0xD8 else { return nil }
        var i = 2
        while i + 3 < b.count {
            guard b[i] == 0xFF else { return nil }
            var marker = b[i + 1]
            // Fill bytes before a marker.
            while marker == 0xFF, i + 2 < b.count {
                i += 1
                marker = b[i + 1]
            }
            i += 2
            // Markers without a length.
            if marker == 0x01 || (0xD0...0xD7).contains(marker) { continue }
            // The picture's data starts (or the file ends) before a frame header: none.
            if marker == 0xDA || marker == 0xD9 { return nil }
            guard i + 1 < b.count else { return nil }
            let length = Int(b[i]) << 8 | Int(b[i + 1])
            guard length >= 2 else { return nil }
            let frames: Set<UInt8> = [0xC0, 0xC1, 0xC2, 0xC3, 0xC5, 0xC6, 0xC7, 0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF]
            if frames.contains(marker) {
                guard length >= 7, i + 6 < b.count else { return nil }
                let height = Int(b[i + 3]) << 8 | Int(b[i + 4])
                let width = Int(b[i + 5]) << 8 | Int(b[i + 6])
                return (width, height)
            }
            i += length
        }
        return nil
    }

    /// A JPEG within Link's limits: its size, and its frame's sides and pixels, so nothing
    /// bigger is ever decoded or sent.
    public static func acceptable(_ data: Data) -> Bool {
        guard !data.isEmpty, data.count <= maxBytes, let size = jpegSize(data) else { return false }
        return size.width >= 1 && size.height >= 1 && size.width <= maxEdge && size.height <= maxEdge && size.width * size.height <= maxPixels
    }

    /// The photo in Link's answer, or nil when it isn't base64 of an acceptable JPEG.
    public static func decode(_ photo: WhatsAppPhoto) -> Data? {
        // 2 MiB of JPEG is at most this much base64: anything longer is refused unread.
        guard photo.jpeg.utf8.count <= (maxBytes + 2) / 3 * 4 else { return nil }
        guard let data = Data(base64Encoded: photo.jpeg), acceptable(data) else { return nil }
        return data
    }

    /// The caption as it goes: "" for none (only blanks), else what `WhatsAppRules.checkText`
    /// allows.
    public static func caption(_ raw: String) -> WhatsAppRules.TextCheck {
        if raw.allSatisfy({ $0.isWhitespace }) { return .ok("") }
        return WhatsAppRules.checkText(raw)
    }

    // MARK: Reply suggestions

    /// Replies shown at most.
    public static let maxReplies = 3
    /// A reply's characters at most (contract.MaxWhatsAppSuggestionChars).
    public static let maxReplyChars = 100

    /// Link's replies as they may show: trimmed, one line, short, sendable, no repeats, three
    /// at most. Anything odd is left out rather than shown.
    public static func replies(_ raw: [String]) -> [String] {
        var out: [String] = []
        for r in raw {
            let t = r.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !t.isEmpty, t.count <= maxReplyChars else { continue }
            guard !t.unicodeScalars.contains(where: { CharacterSet.controlCharacters.contains($0) || CharacterSet.newlines.contains($0) }) else { continue }
            guard case .ok = WhatsAppRules.checkText(t) else { continue }
            guard !out.contains(where: { $0.caseInsensitiveCompare(t) == .orderedSame }) else { continue }
            out.append(t)
            if out.count == maxReplies { break }
        }
        return out
    }
}
