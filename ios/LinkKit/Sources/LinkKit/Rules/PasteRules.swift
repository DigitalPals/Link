import Foundation

/// Paste on the keypad: the number in a piece of copied text, as the keypad holds it. The
/// Android app runs the same rule (`PasteRules.number`), and what it returns goes on the
/// keypad as if typed, so the call button's number rules (`NumberRules.normalizeOutbound`)
/// still decide whether Link may call it.
///
/// 1. A leading `tel:` (any case) is dropped and its `%XX` escapes decoded. Then the first
///    run in the text that looks like a number and has at least 3 digits: an optional leading
///    `+` (or `00`), then digits, `*`, `#` and the separators space, no-break space (U+00A0,
///    U+202F), `-`, U+2011, `.`, `/`, `(` and `)`. Anything before it ("Call me on", a
///    shorter run such as "room 4") is skipped; the run ends at the first other character.
/// 2. An international number's `(0)` after the country code goes (`+31 (0)6 …` → `+316…`),
///    then every separator.
/// 3. `00` becomes `+` (`0031…` → `+31…`, `0049…` → `+49…`).
/// 4. A Dutch `+31…` becomes national (`0…`); other countries stay `+CC…`.
/// 5. 3 to 15 digits, or no number (nil): the keypad then stays as it was.
public enum PasteRules {
    public static let minDigits = 3
    public static let maxDigits = 15

    public static func number(_ text: String) -> String? {
        var text = text.trimmingCharacters(in: .whitespacesAndNewlines)
        if text.lowercased().hasPrefix("tel:") {
            let rest = String(text.dropFirst(4))
            text = rest.removingPercentEncoding ?? rest
        }
        guard let run = firstRun(Array(text.unicodeScalars)) else { return nil }
        var s = run
        let international = s.hasPrefix("+") || s.hasPrefix("00")
        if international, let zero = s.range(of: "(0)") { s.removeSubrange(zero) }
        var out = ""
        for c in s.unicodeScalars where !separator(c) {
            out.unicodeScalars.append(c)
        }
        if out.hasPrefix("00") { out = "+" + out.dropFirst(2) }
        if DialingProfile.current.isDutch, out.hasPrefix("+31") { out = "0" + out.dropFirst(3) }
        let digits = out.unicodeScalars.filter(isDigit).count
        guard digits >= minDigits, digits <= maxDigits else { return nil }
        return out
    }

    /// The first number-looking run, as written (separators still in it).
    static func firstRun(_ s: [Unicode.Scalar]) -> String? {
        var i = 0
        while i < s.count {
            guard starts(s, at: i) else {
                i += 1
                continue
            }
            var run = String.UnicodeScalarView()
            var j = i
            if s[j] == "+" {
                run.append("+")
                j += 1
            }
            while j < s.count, isDigit(s[j]) || s[j] == "*" || s[j] == "#" || separator(s[j]) {
                run.append(s[j])
                j += 1
            }
            if run.filter(isDigit).count >= minDigits { return String(run) }
            i = j
        }
        return nil
    }

    /// A run starts at a digit, `*`, `#`, or a `+` or `(` with a digit, `*` or `#` soon after it.
    private static func starts(_ s: [Unicode.Scalar], at i: Int) -> Bool {
        let c = s[i]
        if isDigit(c) || c == "*" || c == "#" { return true }
        guard c == "+" || c == "(" else { return false }
        var j = i + 1
        while j < s.count, s[j] == "(" || s[j] == " " || s[j] == "\u{00A0}" { j += 1 }
        return j < s.count && (isDigit(s[j]) || s[j] == "*" || s[j] == "#")
    }

    private static func isDigit(_ c: Unicode.Scalar) -> Bool { c.value >= 0x30 && c.value <= 0x39 }

    /// Space, no-break space (and the narrow one), `-`, the non-breaking hyphen, `.`, `/`, `(`, `)`.
    private static func separator(_ c: Unicode.Scalar) -> Bool {
        switch c.value {
        case 0x20, 0xA0, 0x202F, 0x2D, 0x2011, 0x2E, 0x2F, 0x28, 0x29: true
        default: false
        }
    }
}
