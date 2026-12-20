import Foundation

/// Text as search compares it, a port of the contract's `foldSearchText`
/// (server/callsvc/contract/search.go), character by character: whitespace trimmed and
/// every run of it made one space; combining diacritical marks (U+0300–U+036F) dropped;
/// simple case folding (lower case of the upper case, so "Å" and "å" are one); then the
/// Latin letters with diacritics and the ligatures of Latin-1 Supplement and Latin
/// Extended-A to their base letters ("ø" → "o", "ß" → "ss", "æ" → "ae", "ĳ" → "ij").
public enum SearchFold {
    public static func fold(_ text: String) -> String {
        var bytes: [UInt8] = []
        foldUTF8(text, into: &bytes)
        return String(decoding: bytes, as: UTF8.self)
    }

    /// The folded scalars.
    static func scalars(_ text: String) -> [Unicode.Scalar] {
        Array(fold(text).unicodeScalars)
    }

    /// The folded text as UTF-8, appended to `out`: the same as `fold`, without making a
    /// `String`. Scalars below U+0180 (ASCII, Latin-1 Supplement, Latin Extended-A: every
    /// letter `table` knows) come from a table made once from the rules below; any other
    /// scalar goes through them.
    static func foldUTF8(_ text: String, into out: inout [UInt8]) {
        if let done: Void = text.utf8.withContiguousStorageIfAvailable({ foldUTF8($0, into: &out) }) { return done }
        Array(text.utf8).withUnsafeBufferPointer { foldUTF8($0, into: &out) }
    }

    static func foldUTF8(_ b: UnsafeBufferPointer<UInt8>, into out: inout [UInt8]) {
        let base = out.count
        var space = false
        var i = 0
        let n = b.count
        let lut = Self.lut
        while i < n {
            let v = UTF8Scalars.decode(b, &i)
            if v < 0x180 {
                let e = lut[Int(v)]
                if e == FoldEntry.whitespace {
                    space = true
                    continue
                }
                if space && out.count > base { out.append(0x20) }
                space = false
                FoldEntry.append(e, to: &out)
                continue
            }
            let r = Unicode.Scalar(v)!
            if r.properties.isWhitespace {
                space = true
                continue
            }
            if v >= 0x300 && v <= 0x36F { continue }
            if space && out.count > base { out.append(0x20) }
            space = false
            fold(r) { UTF8Scalars.append($0, to: &out) }
        }
    }

    /// One scalar that isn't whitespace or a combining mark, folded: the port of the
    /// contract's rules (`unicode.ToLower(unicode.ToUpper(r))`, then `searchFoldTable`).
    @inline(__always)
    static func fold(_ r: Unicode.Scalar, _ emit: (UInt32) -> Void) {
        let folded = simpleLower(simpleUpper(r))
        if let base = table[folded] {
            for s in base.unicodeScalars { emit(s.value) }
        } else {
            emit(folded.value)
        }
    }

    /// Go's `unicode.ToUpper`: the one-scalar upper case, else the scalar itself ("ß" has
    /// none of its own).
    static func simpleUpper(_ r: Unicode.Scalar) -> Unicode.Scalar {
        let upper = r.properties.uppercaseMapping.unicodeScalars
        return upper.count == 1 ? upper.first! : r
    }

    /// Go's `unicode.ToLower`: the one-scalar lower case ("İ" → "i", where the full mapping
    /// adds a combining dot).
    static func simpleLower(_ r: Unicode.Scalar) -> Unicode.Scalar {
        r.properties.lowercaseMapping.unicodeScalars.first ?? r
    }

    /// A letter or a decimal digit (Go's `unicode.IsLetter || unicode.IsDigit`): what a
    /// word is made of.
    static func wordScalar(_ s: Unicode.Scalar) -> Bool {
        switch s.properties.generalCategory {
        case .uppercaseLetter, .lowercaseLetter, .titlecaseLetter, .modifierLetter, .otherLetter, .decimalNumber: true
        default: false
        }
    }

    /// `wordScalar` by value, with ASCII and the table's range looked up.
    @inline(__always)
    static func wordValue(_ v: UInt32) -> Bool {
        if v < 0x80 {
            return (v >= 0x30 && v <= 0x39) || (v | 0x20 >= 0x61 && v | 0x20 <= 0x7A)
        }
        if v < 0x180 { return wordLut[Int(v)] }
        return Unicode.Scalar(v).map(wordScalar) ?? false
    }

    /// The contract's `searchFoldTable`.
    static let table: [Unicode.Scalar: String] = {
        let groups: [(String, String)] = [
            ("àáâãäåāăą", "a"), ("æ", "ae"), ("çćĉċč", "c"), ("ðďđ", "d"), ("èéêëēĕėęě", "e"), ("ĝğġģ", "g"),
            ("ĥħ", "h"), ("ìíîïĩīĭį", "i"), ("ĳ", "ij"), ("ĵ", "j"), ("ķ", "k"), ("ĺļľŀł", "l"), ("ñńņň", "n"),
            ("òóôõöøōŏő", "o"), ("œ", "oe"), ("ŕŗř", "r"), ("śŝşš", "s"), ("ß", "ss"), ("ţťŧ", "t"), ("þ", "th"),
            ("ùúûüũūŭůűų", "u"), ("ŵ", "w"), ("ýÿŷ", "y"), ("źżž", "z"),
        ]
        var m: [Unicode.Scalar: String] = [:]
        for (from, to) in groups {
            for r in from.unicodeScalars { m[r] = to }
        }
        return m
    }()

    /// U+0000–U+017F folded, made once by the rules above: one entry per scalar
    /// (`FoldEntry`), so the common case is an array read.
    static let lut: [UInt64] = (0..<0x180).map { v -> UInt64 in
        let r = Unicode.Scalar(UInt32(v))!
        if r.properties.isWhitespace { return FoldEntry.whitespace }
        var out: [UInt32] = []
        fold(r) { out.append($0) }
        return FoldEntry.make(out)
    }

    static let wordLut: [Bool] = (0..<0x180).map { wordScalar(Unicode.Scalar(UInt32($0))!) }
}

/// A folded scalar's output, packed: up to two scalars of 21 bits and their count.
enum FoldEntry {
    static let whitespace: UInt64 = 1 << 63

    static func make(_ scalars: [UInt32]) -> UInt64 {
        precondition(scalars.count >= 1 && scalars.count <= 2, "a fold gives one or two scalars")
        var e = UInt64(scalars.count) << 42 | UInt64(scalars[0])
        if scalars.count == 2 { e |= UInt64(scalars[1]) << 21 }
        return e
    }

    @inline(__always)
    static func append(_ e: UInt64, to out: inout [UInt8]) {
        UTF8Scalars.append(UInt32(e & 0x1F_FFFF), to: &out)
        if e >> 42 == 2 { UTF8Scalars.append(UInt32((e >> 21) & 0x1F_FFFF), to: &out) }
    }
}

/// Reading and writing Unicode scalars as UTF-8 bytes (Swift strings hold valid UTF-8).
enum UTF8Scalars {
    /// The scalar at `i`; `i` moves past it.
    @inline(__always)
    static func decode(_ b: UnsafeBufferPointer<UInt8>, _ i: inout Int) -> UInt32 {
        let c0 = UInt32(b[i])
        if c0 < 0x80 {
            i += 1
            return c0
        }
        if c0 < 0xE0 {
            let v = (c0 & 0x1F) << 6 | (UInt32(b[i + 1]) & 0x3F)
            i += 2
            return v
        }
        if c0 < 0xF0 {
            let v = (c0 & 0x0F) << 12 | (UInt32(b[i + 1]) & 0x3F) << 6 | (UInt32(b[i + 2]) & 0x3F)
            i += 3
            return v
        }
        let v = (c0 & 0x07) << 18 | (UInt32(b[i + 1]) & 0x3F) << 12 | (UInt32(b[i + 2]) & 0x3F) << 6 | (UInt32(b[i + 3]) & 0x3F)
        i += 4
        return v
    }

    @inline(__always)
    static func append(_ v: UInt32, to out: inout [UInt8]) {
        if v < 0x80 {
            out.append(UInt8(v))
        } else if v < 0x800 {
            out.append(UInt8(0xC0 | (v >> 6)))
            out.append(UInt8(0x80 | (v & 0x3F)))
        } else if v < 0x10000 {
            out.append(UInt8(0xE0 | (v >> 12)))
            out.append(UInt8(0x80 | ((v >> 6) & 0x3F)))
            out.append(UInt8(0x80 | (v & 0x3F)))
        } else {
            out.append(UInt8(0xF0 | (v >> 18)))
            out.append(UInt8(0x80 | ((v >> 12) & 0x3F)))
            out.append(UInt8(0x80 | ((v >> 6) & 0x3F)))
            out.append(UInt8(0x80 | (v & 0x3F)))
        }
    }

    /// The byte offsets in folded UTF-8 where a word may start: the first scalar, and every
    /// scalar after one that isn't a letter or a digit (`ContactSearch.searchName`).
    static func wordStarts(_ folded: UnsafeBufferPointer<UInt8>, into out: inout [Int32]) {
        var i = 0
        var previousWord = false
        while i < folded.count {
            let at = i
            let v = decode(folded, &i)
            if at == 0 || !previousWord { out.append(Int32(at)) }
            previousWord = SearchFold.wordValue(v)
        }
    }
}

/// A number from Recents or Messages that search and the keypad can suggest: E.164 (or as
/// the server wrote it) and when it was last called or texted.
public struct RecentNumber: Sendable, Equatable {
    public var number: String
    public var at: Date

    public init(number: String, at: Date) {
        self.number = number
        self.at = at
    }
}

/// One search result, keypad suggestion or "To" suggestion.
public struct ContactResult: Sendable, Equatable, Identifiable, Hashable {
    public enum Kind: Sendable, Equatable, Hashable { case favourite, contact, number }

    public var kind: Kind
    /// The number as the address book or the server has it.
    public var number: String
    /// The contact's whole name; nil for a number that isn't a contact.
    public var name: String?
    /// The number's label in the address book ("Mobile", "Work").
    public var label: String?
    public var contactId: String?

    public init(kind: Kind, number: String, name: String? = nil, label: String? = nil, contactId: String? = nil) {
        self.kind = kind
        self.number = number
        self.name = name
        self.label = label
        self.contactId = contactId
    }

    public var id: String { "\(kind)|\(contactId ?? "")|\(number)" }

    /// The name, or the number in the Dutch format.
    public var title: String { name ?? ContactText.number(number) }

    /// Under a name: "06 1234 5678 · Mobile"; under a number: its kind, if any.
    public var subtitle: String? {
        if name != nil { return ContactText.numberLine(dialable, label: label) }
        return PhoneFormat.kindLabel(dialable)
    }

    /// The number to call, text or star (`+31 (0)6…` and extensions read right).
    public var dialable: String { ContactNumber.dialable(number) }
}

/// A query made ready once for many names and numbers: folded for names, and its digits
/// for numbers (what `searchName` and `searchNumber` do to it each time).
public struct SearchQuery: Sendable {
    public let text: String
    /// The folded query as UTF-8; empty: no name matches.
    let folded: [UInt8]
    /// The query's ASCII digits with a leading `00` dropped; fewer than two: no number matches.
    let digits: [UInt8]
    /// Only whitespace (or nothing): Recents' and Messages' search keep everything.
    public let isBlank: Bool

    public init(_ query: String) {
        text = query
        var f: [UInt8] = []
        SearchFold.foldUTF8(query, into: &f)
        folded = f
        var d: [UInt8] = []
        for b in query.utf8 where b >= 0x30 && b <= 0x39 { d.append(b) }
        if d.count >= 2, d[0] == 0x30, d[1] == 0x30 { d.removeFirst(2) }
        digits = d
        isBlank = query.allSatisfy(\.isWhitespace)
    }

    var searchesNames: Bool { !folded.isEmpty }
    var searchesNumbers: Bool { digits.count >= 2 }

    /// `ContactSearch.searchName` for this query.
    public func matchesName(_ name: String) -> Bool {
        guard !folded.isEmpty else { return false }
        var n: [UInt8] = []
        n.reserveCapacity(name.utf8.count)
        SearchFold.foldUTF8(name, into: &n)
        return n.withUnsafeBufferPointer { nb in folded.withUnsafeBufferPointer { Self.wordPrefix($0, of: nb) } }
    }

    /// The folded query starts a word of the folded name `n`.
    static func wordPrefix(_ q: UnsafeBufferPointer<UInt8>, of n: UnsafeBufferPointer<UInt8>) -> Bool {
        let qn = q.count
        guard qn > 0, n.count >= qn else { return false }
        var i = 0
        var previousWord = false
        while i + qn <= n.count {
            let at = i
            let v = UTF8Scalars.decode(n, &i)
            if !previousWord, memcmp(n.baseAddress! + at, q.baseAddress!, qn) == 0 { return true }
            previousWord = SearchFold.wordValue(v)
        }
        return false
    }

    /// `ContactSearch.searchNumber` for this query and a contact key (or anything else).
    public func matchesKey(_ key: String) -> Bool {
        guard searchesNumbers else { return false }
        var k = Array(key.utf8)
        let plus = k.first == 0x2B
        if plus { k.removeFirst() }
        // Anything that isn't a key matches nothing.
        guard !k.isEmpty, k.allSatisfy({ $0 >= 0x30 && $0 <= 0x39 }) else { return false }
        let dutch = plus && k.count >= 2 && k[0] == 0x33 && k[1] == 0x31
        return k.withUnsafeBufferPointer { matchesDigits($0, dutch: dutch) }
    }

    /// The query's digits are in a key's `digits` (the key without its `+`), or, for a Dutch
    /// key, in its national form `0` + the digits after `31`.
    @inline(__always)
    func matchesDigits(_ digits: UnsafeBufferPointer<UInt8>, dutch: Bool) -> Bool {
        let needle = self.digits
        let m = needle.count
        guard m >= 2, digits.count >= 1 else { return false }
        return needle.withUnsafeBufferPointer { nd in
            if digits.count >= m {
                for i in 0...(digits.count - m) where digits[i] == nd[0] {
                    if memcmp(digits.baseAddress! + i, nd.baseAddress!, m) == 0 { return true }
                }
            }
            // "0" + digits[2...] holds the needle only where `digits` doesn't, at its start.
            guard dutch, nd[0] == 0x30, digits.count - 2 >= m - 1 else { return false }
            return memcmp(digits.baseAddress! + 2, nd.baseAddress! + 1, m - 1) == 0
        }
    }

    /// Recents' and Messages' search (`ContactSearch.find`): a blank query keeps everything.
    public func matches(name: String?, number: String?) -> Bool {
        guard !isBlank else { return true }
        if let name, matchesName(name) { return true }
        if let number, searchesNumbers, let key = ContactNumber.key(number), matchesKey(key) { return true }
        return false
    }
}

/// Finding people and numbers (docs/design/contacts README 4, contract `SearchName` and
/// `SearchNumber`; the Go tests, Android and these rules all run
/// server/callsvc/contract/testdata/contact_search.json).
public enum ContactSearch {
    /// A name matches when the folded query starts a word of the folded name: at its start,
    /// or after a character that isn't a letter or a digit ("an" finds "Ånne" and
    /// "Jan-Anna", not "Johan"). An empty query matches nothing.
    public static func searchName(_ query: String, _ name: String) -> Bool {
        SearchQuery(query).matchesName(name)
    }

    /// A number matches when the query's digits (a leading `00` dropped; at least two) are
    /// part of the contact key's digits without the `+`, or, for a Dutch key, of its national
    /// form: `0612`, `612` and `31612` all find `+31612345678`.
    public static func searchNumber(_ query: String, _ contactKey: String) -> Bool {
        SearchQuery(query).matchesKey(contactKey)
    }

    /// `searchNumber` on a number as written (no key: no match).
    public static func matches(_ query: String, number: String) -> Bool {
        guard let key = ContactNumber.key(number) else { return false }
        return searchNumber(query, key)
    }

    /// Recents' and Messages' search: the name as shown by `searchName` ("Odido" too), or
    /// the number by `searchNumber`. An empty query keeps everything.
    public static func find(_ query: String, name: String?, number: String?) -> Bool {
        SearchQuery(query).matches(name: name, number: number)
    }

    /// Numbers called or texted, newest first, each once (by contact key); withheld calls
    /// and senders' names ("Odido") have no number.
    public static func recentNumbers(history: [HistoryEntry], messages: [SMSMessage]) -> [RecentNumber] {
        // Each number as written once, at its latest: an older use of the same number can
        // never come first for its key.
        var latest: [String: Date] = [:]
        func offer(_ number: String, _ at: Date) {
            if let cur = latest[number], cur >= at { return }
            latest[number] = at
        }
        for e in history {
            guard let n = e.remote.shownNumber, let at = Timestamp.parse(e.startedAt) else { continue }
            offer(n, at)
        }
        for m in messages {
            guard let at = Timestamp.parse(m.createdAt) else { continue }
            offer(m.peer, at)
        }
        var seen = Set<String>()
        return latest
            .map { RecentNumber(number: $0.key, at: $0.value) }
            .sorted { $0.at != $1.at ? $0.at > $1.at : $0.number < $1.number }
            .filter { r in ContactNumber.key(r.number).map { seen.insert($0).inserted } ?? false }
    }

    /// Search results in the design's order: favourites (in their order), then contacts A–Z,
    /// then numbers from Recents and Messages that aren't contacts or favourites, newest
    /// first.
    ///
    /// - Parameters:
    ///   - byName: false on the keypad, which matches digits only.
    ///   - perNumber: a row per matching number (the keypad and "To"); otherwise one row per
    ///     contact, with its first matching number (Contacts' search).
    ///   - limit: at most this many results (the first ones, as without a limit).
    public static func search(
        _ query: String, favourites: [String], names: ContactNames, recent: [RecentNumber], byName: Bool = true, perNumber: Bool = false,
        limit: Int? = nil
    ) -> [ContactResult] {
        names.results(SearchQuery(query), favourites: favourites, recent: recent, byName: byName, perNumber: perNumber, limit: limit)
    }

    /// The part of `shown` a query matched, to set it in bold: a name's word start, or the
    /// digits of a number as Link writes it ("06 12" in "06 1234 5678"). Nil when it can't
    /// be placed.
    public static func highlight(_ query: String, in shown: String, isNumber: Bool) -> Range<String.Index>? {
        isNumber ? digitRange(query, in: shown) : nameRange(query, in: shown)
    }

    static func nameRange(_ query: String, in name: String) -> Range<String.Index>? {
        var qBytes: [UInt8] = []
        SearchFold.foldUTF8(query, into: &qBytes)
        guard !qBytes.isEmpty else { return nil }
        var q: [UInt32] = []
        qBytes.withUnsafeBufferPointer { b in
            var i = 0
            while i < b.count { q.append(UTF8Scalars.decode(b, &i)) }
        }
        // Fold each character on its own, remembering which character each scalar came from.
        var folded: [UInt32] = []
        var owner: [String.Index] = []
        folded.reserveCapacity(name.utf8.count)
        owner.reserveCapacity(name.utf8.count)
        let lut = SearchFold.lut
        var i = name.startIndex
        while i < name.endIndex {
            let next = name.index(after: i)
            let scalars = name.unicodeScalars[i..<next]
            if scalars.allSatisfy(\.properties.isWhitespace) {
                if let last = folded.last, last != 0x20 {
                    folded.append(0x20)
                    owner.append(i)
                }
                i = next
                continue
            }
            // `SearchFold.fold` of this one character.
            var space = false
            let base = folded.count
            for r in scalars {
                let v = r.value
                if v < 0x180 {
                    let e = lut[Int(v)]
                    if e == FoldEntry.whitespace {
                        space = true
                        continue
                    }
                    if space && folded.count > base {
                        folded.append(0x20)
                        owner.append(i)
                    }
                    space = false
                    folded.append(UInt32(e & 0x1F_FFFF))
                    owner.append(i)
                    if e >> 42 == 2 {
                        folded.append(UInt32((e >> 21) & 0x1F_FFFF))
                        owner.append(i)
                    }
                    continue
                }
                if r.properties.isWhitespace {
                    space = true
                    continue
                }
                if v >= 0x300 && v <= 0x36F { continue }
                if space && folded.count > base {
                    folded.append(0x20)
                    owner.append(i)
                }
                space = false
                SearchFold.fold(r) { s in
                    folded.append(s)
                    owner.append(i)
                }
            }
            i = next
        }
        guard folded.count >= q.count else { return nil }
        for i in 0...(folded.count - q.count) where i == 0 || !SearchFold.wordValue(folded[i - 1]) {
            guard folded[i] == q[0], folded[i..<(i + q.count)].elementsEqual(q) else { continue }
            let start = owner[i]
            let end = name.index(after: owner[i + q.count - 1])
            return start..<end
        }
        return nil
    }

    static func digitRange(_ query: String, in shown: String) -> Range<String.Index>? {
        var q = query.filter { $0.isASCII && $0.isNumber }
        if q.hasPrefix("00") { q = String(q.dropFirst(2)) }
        guard q.count >= 2 else { return nil }
        let positions = shown.indices.filter { shown[$0].isASCII && shown[$0].isNumber }
        let digits = String(positions.map { shown[$0] })
        var needles = [q]
        if q.hasPrefix("31") { needles.append("0" + q.dropFirst(2)) }
        for needle in needles {
            guard let r = digits.range(of: needle) else { continue }
            let from = digits.distance(from: digits.startIndex, to: r.lowerBound)
            let to = from + needle.count - 1
            return positions[from]..<shown.index(after: positions[to])
        }
        return nil
    }
}

/// Initials and one of five tints for a person's avatar, from the name alone, so a contact
/// looks the same everywhere and on both phones.
public enum Avatar {
    public static let tints = 5

    /// "AV" for "Anna de Vries", "M" for "Mam": the first letter or digit of the first and
    /// of the last word, in capitals.
    public static func initials(_ name: String) -> String {
        let words = name.split(whereSeparator: { $0.isWhitespace })
        func lead(_ word: Substring) -> String? { word.first { $0.isLetter || $0.isNumber }.map { String($0).uppercased() } }
        guard let first = words.first.flatMap(lead) else { return "" }
        guard words.count > 1, let last = words.last.flatMap(lead) else { return first }
        return first + last
    }

    /// 0 to 4: the sum of the trimmed name's Unicode scalar values, modulo 5.
    public static func tint(_ name: String) -> Int {
        let sum = name.trimmingCharacters(in: .whitespacesAndNewlines).unicodeScalars.reduce(0) { $0 &+ Int($1.value) }
        return sum % tints
    }
}
