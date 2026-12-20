import Foundation
import SwiftUI

/// Leave message text literal. Only web addresses detected on the device become links.
struct MessageText: View {
    private static let detector = try? NSDataDetector(types: NSTextCheckingResult.CheckingType.link.rawValue)
    private let text: AttributedString
    private let linkColor: Color

    init(_ body: String, linkColor: Color) {
        text = Self.linked(body)
        self.linkColor = linkColor
    }

    var body: some View {
        Text(text).tint(linkColor)
    }

    static func linked(_ body: String) -> AttributedString {
        var result = AttributedString(body)
        guard let detector else { return result }
        for match in detector.matches(in: body, range: NSRange(body.startIndex..., in: body)) {
            guard let url = match.url, let scheme = url.scheme?.lowercased(),
                  scheme == "https" || scheme == "http", url.host?.isEmpty == false,
                  let range = Range(match.range, in: result) else { continue }
            result[range].link = url
            result[range].underlineStyle = .single
        }
        return result
    }
}
