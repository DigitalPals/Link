import Foundation

/// The contact number key (docs/call-service-api.md 4.4, "Contact number key"): a port of
/// `contract.ContactKey` (server/callsvc/contract/contacts.go). A number Link shows (a call's
/// `remote.number`, an SMS `peer`, a history entry) and a number in the phone's address book
/// match when their keys are equal. The Go tests, the Android app and these rules all run
/// server/callsvc/contract/testdata/contact_numbers.json.
public enum ContactNumber {
    /// The key, or nil when there is none (an alphanumeric sender, letters, `*`, `#`, too
    /// few or too many digits). Works on Unicode scalars, as Go works on runes.
    public static func key(_ raw: String) -> String? {
        if let k = raw.utf8.withContiguousStorageIfAvailable({ key(utf8: $0) }) { return k }
        return Array(raw.utf8).withUnsafeBufferPointer { key(utf8: $0) }
    }

    /// `key` on the UTF-8 bytes, in one pass and without building anything but the result.
    /// The markers it looks for are ASCII; other scalars are decoded only to tell a separator
    /// (skipped) from anything else (no key).
    static func key(utf8 b: UnsafeBufferPointer<UInt8>) -> String? {
        let n = b.count
        var i = 0
        // 1. A leading "tel:" in any case.
        if n >= 4, b[0] | 0x20 == 0x74, b[1] | 0x20 == 0x65, b[2] | 0x20 == 0x6C, b[3] == 0x3A { i = 4 }
        // The digits go from `bufferStart` on, leaving room in front for "31" (step 7); a
        // '+' is a flag and is written just before the digits at the end.
        let bufferStart = 2
        let capacity = bufferStart + 24
        return withUnsafeTemporaryAllocation(of: UInt8.self, capacity: capacity) { out -> String? in
            var len = bufferStart
            var plus = false
            scan: while i < n {
                let c = b[i]
                if c < 0x80 {
                    // 2. Cut at the first extension marker: , ; p P w W x X, or "ext" in any case.
                    if c | 0x20 == 0x65, i + 2 < n, b[i + 1] | 0x20 == 0x78, b[i + 2] | 0x20 == 0x74 { break scan }
                    switch c {
                    case 0x2C, 0x3B, 0x70, 0x50, 0x77, 0x57, 0x78, 0x58: break scan
                    default: break
                    }
                    i += 1
                    // 3 and 4. Drop separators; keep only an optional leading '+' and ASCII digits.
                    if separator(UInt32(c)) { continue }
                    if c >= 0x30 && c <= 0x39 {
                        // So many digits can't come down to 15: no key whatever follows.
                        guard len < capacity else { return nil }
                        out[len] = c
                        len += 1
                    } else if c == 0x2B && !plus && len == bufferStart {
                        plus = true
                    } else {
                        return nil
                    }
                } else {
                    let v = UTF8Scalars.decode(b, &i)
                    if !separator(v) { return nil }
                }
            }
            var from = bufferStart
            // 5. 00 → +
            if !plus, len - from >= 2, out[from] == 0x30, out[from + 1] == 0x30 {
                plus = true
                from += 2
            }
            let count = len - from + (plus ? 1 : 0)
            if plus, count >= 5, out[from] == 0x33, out[from + 1] == 0x31, out[from + 2] == 0x30 {
                // 6. "+31 (0)6…": only digits follow the '+'. Drop the 0.
                out[from + 2] = out[from + 1]
                out[from + 1] = out[from]
                from += 1
            } else if DialingProfile.current.isDutch, !plus, count >= 2, out[from] == 0x30, out[from + 1] >= 0x31, out[from + 1] <= 0x39 {
                // 7. National: the 0 becomes +31.
                out[from] = 0x31
                out[from - 1] = 0x33
                from -= 1
                plus = true
            }
            // 8. Anything else keeps its digits. 9. 3 to 15 digits.
            let digits = len - from
            guard digits >= 3, digits <= 15 else { return nil }
            if plus {
                from -= 1
                out[from] = 0x2B
            }
            return String(decoding: UnsafeBufferPointer(rebasing: out[from..<len]), as: UTF8.self)
        }
    }

    /// A number picked from Contacts, as the keypad and "To" take it: the key when there is
    /// one (so `+31 (0)6…`, `tel:` and extensions read right), otherwise the number as
    /// written. The normal number rules decide whether it can be called or texted.
    public static func dialable(_ raw: String) -> String {
        key(raw) ?? raw.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    /// Whitespace (Unicode White_Space), format and direction marks, and `- . / ( )` and the
    /// dashes U+2010–U+2015: exactly `contactSeparator` in contacts.go.
    static func separator(_ r: UInt32) -> Bool {
        switch r {
        case 0x09...0x0D, 0x20, 0x85, 0xA0, 0x1680, 0x2000...0x200A, 0x2028, 0x2029, 0x202F, 0x205F, 0x3000:
            return true // White_Space
        case 0x200B...0x200F, 0x202A...0x202E, 0x2060...0x2069, 0xFEFF:
            return true // format and direction marks
        case 0x2D, 0x2E, 0x2F, 0x28, 0x29, 0x2010...0x2015:
            return true // - . / ( ) and dashes
        default:
            return false
        }
    }
}

/// A contact whose number matches: the name to show and that number's label ("Mobile",
/// "Work", a custom label), as the address book says it.
public struct ContactMatch: Sendable, Equatable, Hashable {
    public var name: String
    public var label: String?

    public init(name: String, label: String? = nil) {
        self.name = name
        self.label = label
    }
}

/// One phone number of a contact card.
public struct ContactPhone: Sendable, Equatable {
    public var number: String
    public var label: String?

    public init(_ number: String, label: String? = nil) {
        self.number = number
        self.label = label
    }
}

/// One contact as the address book gives it, for building the index.
public struct ContactCard: Sendable, Equatable {
    public var id: String
    /// The name as the address book shows it ("Anna de Vries", a company's name).
    public var name: String
    /// The first name, for a favourite's tile ("Anna"); nil for a company.
    public var givenName: String?
    /// A favourite (Android's starred). iOS has no public API for the Phone app's
    /// favourites, so the iPhone passes false.
    public var starred: Bool
    public var phones: [ContactPhone]
    /// The address book has a photo for it; false: no photo is asked for.
    public var hasPhoto: Bool

    public init(id: String, name: String, givenName: String? = nil, starred: Bool = false, phones: [ContactPhone], hasPhoto: Bool = true) {
        self.id = id
        self.name = name
        self.givenName = givenName
        self.starred = starred
        self.phones = phones
        self.hasPhoto = hasPhoto
    }
}

/// A contact as Link's Contacts list and person page show it: the name, the first name, its
/// numbers with their labels, and where it sorts.
public struct ContactPerson: Sendable, Equatable, Identifiable, Hashable {
    /// The address book's identifier (memory only).
    public var id: String
    public var name: String {
        didSet { section = Self.section(of: name) }
    }
    public var givenName: String?
    public var phones: [ContactPhone]
    /// The address book has a photo for it (true when it isn't known).
    public var hasPhoto: Bool
    /// The A–Z list's section: the name's first letter without accents, "#" for anything
    /// else (a digit, a symbol, another script). Worked out once, with the name.
    public private(set) var section: String

    public init(id: String, name: String, givenName: String? = nil, phones: [ContactPhone], hasPhoto: Bool = true) {
        self.init(id: id, name: name, givenName: givenName, phones: phones, hasPhoto: hasPhoto, section: Self.section(of: name))
    }

    init(id: String, name: String, givenName: String?, phones: [ContactPhone], hasPhoto: Bool, section: String) {
        self.id = id
        self.name = name
        self.givenName = givenName
        self.phones = phones
        self.hasPhoto = hasPhoto
        self.section = section
    }

    /// "Anna", else the whole name.
    public var shortName: String {
        let given = givenName?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        return given.isEmpty ? name : given
    }

    public static func section(of name: String) -> String {
        var folded: [UInt8] = []
        SearchFold.foldUTF8(name, into: &folded)
        return section(folded: folded)
    }

    /// The section from the folded name: its first scalar that isn't in
    /// `CharacterSet.whitespaces` (folding took out White_Space; Apple's set also holds the
    /// zero width space, which folding keeps).
    static func section(folded: [UInt8]) -> String {
        guard let first = folded.first else { return "#" }
        if first < 0x80 { return first >= 0x61 && first <= 0x7A ? String(UnicodeScalar(first - 0x20)) : "#" }
        for r in String(decoding: folded, as: UTF8.self).unicodeScalars where !CharacterSet.whitespaces.contains(r) {
            return r.value >= 0x61 && r.value <= 0x7A ? String(UnicodeScalar(UInt8(r.value - 0x20))) : "#"
        }
        return "#"
    }

    /// Sorting A–Z: by the name without case and accents, then as written, then by id.
    static func sortedBefore(_ a: ContactPerson, _ b: ContactPerson) -> Bool {
        let sa = a.section, sb = b.section
        if sa != sb { return sa == "#" ? false : (sb == "#" ? true : sa < sb) }
        let fa = SearchFold.fold(a.name), fb = SearchFold.fold(b.name)
        if fa != fb { return fa < fb }
        if a.name != b.name { return a.name < b.name }
        return a.id < b.id
    }
}

extension ContactPhone: Hashable {}

/// Whitespace trimming as `trimmingCharacters(in: .whitespacesAndNewlines)` does it, with
/// the answer for ASCII text found without Foundation.
enum Blank {
    @inline(__always)
    static func asciiSpace(_ b: UInt8) -> Bool { b == 0x20 || (b >= 0x09 && b <= 0x0D) }

    /// The text without leading and trailing whitespace and newlines.
    static func trimmed(_ text: String) -> String {
        let u = text.utf8
        guard let first = u.first, let last = u.last else { return text }
        // Starts and ends with ASCII that isn't whitespace: nothing to trim.
        if first < 0x80, last < 0x80, !asciiSpace(first), !asciiSpace(last) { return text }
        return text.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    /// Nothing but whitespace and newlines (or nothing).
    static func isBlank(_ text: String) -> Bool {
        var ascii = true
        for b in text.utf8 {
            if b >= 0x80 {
                ascii = false
                break
            }
            if !asciiSpace(b) { return false }
        }
        return ascii || text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }
}

/// The in-memory index of the phone's own contacts: contact key → name and label. Built
/// off the main thread from the address book, replaced when the contacts change and on
/// foreground, dropped at sign-out; never written to disk or logged. Empty without access.
///
/// Everything search needs is worked out here once per contact (the folded name and where
/// its words start, each number's key and digits), so a keystroke doesn't fold 1,500 names
/// or work out 3,000 keys again.
public struct ContactNames: Sendable, Equatable {
    /// Contact key → its number in `matches` and `matchPerson`.
    private var keyIds: [String: Int32]
    private var matches: [ContactMatch]
    /// Per key: the index in `people` of the contact `matches` names, or -1.
    private var matchPerson: [Int32]
    private var indexById: [String: Int32]
    /// Every contact with a name and a phone number, A–Z (Link's Contacts list).
    public private(set) var people: [ContactPerson]
    /// The A–Z list's sections: each letter (or "#") and its people in `people`.
    public private(set) var sections: [Section]
    /// Changes with every index built: equal revisions are equal indexes (`==` checks
    /// that first), and screens can keep what they worked out from one.
    public let revision: UInt64
    let search: ContactSearchIndex
    /// Lazily populated list of starrable numbers for Add Favourite, owned by this index so
    /// it disappears with the contacts at sign-out.
    let starrableCache = StarrableCache()

    public struct Section: Sendable, Equatable {
        public var letter: String
        public var range: Range<Int>
    }

    public static let none = ContactNames()

    public init() {
        keyIds = [:]
        matches = []
        matchPerson = []
        indexById = [:]
        people = []
        sections = []
        revision = 0
        search = ContactSearchIndex.empty
    }

    /// Several contacts with one key: a favourite first, then the name (case-insensitive),
    /// then the contact id (docs/call-service-api.md 4.4). Within one contact the first
    /// number with that key gives the label.
    public init(_ cards: [ContactCard]) {
        struct Candidate {
            var starred: Bool
            var name: String
            var id: String
            var match: ContactMatch
        }
        // The rank of the docs: lower wins.
        func lower(_ a: Candidate, than b: Candidate) -> Bool {
            if a.starred != b.starred { return a.starred }
            if a.id == b.id && a.name == b.name { return false }
            return (a.name.lowercased(), a.id) < (b.name.lowercased(), b.id)
        }
        var keyIds: [String: Int32] = [:]
        keyIds.reserveCapacity(cards.count * 2)
        var best: [Candidate] = []
        var unsorted: [ContactPerson] = []
        var unsortedKeys: [[String?]] = []
        var seenIds = Set<String>()
        unsorted.reserveCapacity(cards.count)
        for card in cards {
            let name = Blank.trimmed(card.name)
            guard !name.isEmpty else { continue }
            let keys = card.phones.map { ContactNumber.key($0.number) }
            for (phone, key) in zip(card.phones, keys) {
                guard let key else { continue }
                let candidate = Candidate(starred: card.starred, name: name, id: card.id, match: ContactMatch(name: name, label: phone.label))
                if let id = keyIds[key] {
                    if lower(candidate, than: best[Int(id)]) { best[Int(id)] = candidate }
                } else {
                    keyIds[key] = Int32(best.count)
                    best.append(candidate)
                }
            }
            var phones: [ContactPhone] = []
            var phoneKeys: [String?] = []
            for (phone, key) in zip(card.phones, keys) where key != nil || !Blank.isBlank(phone.number) {
                phones.append(phone)
                phoneKeys.append(key)
            }
            guard !phones.isEmpty, seenIds.insert(card.id).inserted else { continue }
            unsorted.append(ContactPerson(id: card.id, name: name, givenName: card.givenName, phones: phones, hasPhoto: card.hasPhoto, section: ""))
            unsortedKeys.append(phoneKeys)
        }

        // Each name folded once; the order follows from it (`ContactPerson.sortedBefore`).
        var folds: [[UInt8]] = []
        var sortKeys: [(rank: Int, fold: String)] = []
        folds.reserveCapacity(unsorted.count)
        sortKeys.reserveCapacity(unsorted.count)
        for i in unsorted.indices {
            var folded: [UInt8] = []
            SearchFold.foldUTF8(unsorted[i].name, into: &folded)
            let section = ContactPerson.section(folded: folded)
            unsorted[i] = ContactPerson(
                id: unsorted[i].id, name: unsorted[i].name, givenName: unsorted[i].givenName, phones: unsorted[i].phones,
                hasPhoto: unsorted[i].hasPhoto, section: section
            )
            let rank = section == "#" ? 26 : Int(section.utf8.first! - 0x41)
            sortKeys.append((rank, String(decoding: folded, as: UTF8.self)))
            folds.append(folded)
        }
        let order = unsorted.indices.sorted { a, b in
            let ka = sortKeys[a], kb = sortKeys[b]
            if ka.rank != kb.rank { return ka.rank < kb.rank }
            if ka.fold != kb.fold { return ka.fold < kb.fold }
            let pa = unsorted[a], pb = unsorted[b]
            if pa.name != pb.name { return pa.name < pb.name }
            return pa.id < pb.id
        }

        var people: [ContactPerson] = []
        people.reserveCapacity(order.count)
        var indexById: [String: Int32] = [:]
        indexById.reserveCapacity(order.count)
        var sections: [Section] = []
        for i in order {
            let p = unsorted[i]
            indexById[p.id] = Int32(people.count)
            if sections.last?.letter == p.section {
                sections[sections.count - 1].range = sections[sections.count - 1].range.lowerBound..<(people.count + 1)
            } else {
                sections.append(Section(letter: p.section, range: people.count..<(people.count + 1)))
            }
            people.append(p)
        }
        self.keyIds = keyIds
        matches = best.map(\.match)
        matchPerson = best.map { indexById[$0.id] ?? -1 }
        self.indexById = indexById
        self.people = people
        self.sections = sections
        revision = Self.nextRevision()
        search = ContactSearchIndex(
            folds: order.map { folds[$0] },
            phoneKeys: order.map { unsortedKeys[$0].map { $0.flatMap { keyIds[$0] } ?? -1 } },
            keys: keyIds
        )
    }

    private static let revisions = RevisionCounter()

    private static func nextRevision() -> UInt64 { revisions.next() }

    public var isEmpty: Bool { keyIds.isEmpty }
    public var count: Int { keyIds.count }

    /// The contact for a number Link shows, by exact key equality; nil without one.
    public func match(_ number: String?) -> ContactMatch? {
        guard let number, let key = ContactNumber.key(number), let id = keyIds[key] else { return nil }
        return matches[Int(id)]
    }

    /// The contact `match` names for a number, with all its numbers (the person page).
    public func person(for number: String?) -> ContactPerson? {
        guard let number, let key = ContactNumber.key(number), let id = keyIds[key] else { return nil }
        let p = matchPerson[Int(id)]
        return p >= 0 ? people[Int(p)] : nil
    }

    /// A contact by its address-book id; nil once it's gone (deleted, or access changed).
    public func person(id: String) -> ContactPerson? {
        indexById[id].map { people[Int($0)] }
    }

    public static func == (a: ContactNames, b: ContactNames) -> Bool {
        if a.revision == b.revision { return true }
        guard a.keyIds.count == b.keyIds.count, a.people == b.people else { return false }
        for (key, id) in a.keyIds {
            guard let other = b.keyIds[key], a.matches[Int(id)] == b.matches[Int(other)] else { return false }
        }
        return true
    }

    // MARK: Search

    /// `ContactSearch.search` on this index.
    func results(
        _ q: SearchQuery, favourites: [String], recent: [RecentNumber], byName: Bool, perNumber: Bool, limit: Int?
    ) -> [ContactResult] {
        let names = byName && q.searchesNames
        let numbers = q.searchesNumbers
        let most = limit ?? Int.max
        // Nothing can match: the keypad with one digit, a query of spaces.
        guard names || numbers, most > 0 else { return [] }
        let index = search
        var out: [ContactResult] = []
        // Keys shown so far: by number for the index's keys, as text for the others.
        var shown = [Bool](repeating: false, count: matches.count)
        var shownOther = Set<String>()
        var shownContacts = Set<Int32>()

        for f in favourites {
            guard let key = ContactNumber.key(f) else { continue }
            let id = keyIds[key]
            if let id { if shown[Int(id)] { continue } } else if shownOther.contains(key) { continue }
            let match = id.map { matches[Int($0)] }
            let hit = (numbers && q.matchesKey(key)) || (names && match.map { q.matchesName($0.name) } == true)
            guard hit else { continue }
            let person = id.map { matchPerson[Int($0)] } ?? -1
            if let id { shown[Int(id)] = true } else { shownOther.insert(key) }
            if person >= 0 { shownContacts.insert(person) }
            out.append(ContactResult(
                kind: .favourite, number: f, name: match?.name, label: match?.label, contactId: person >= 0 ? people[Int(person)].id : nil
            ))
            if out.count >= most { return out }
        }

        let nameHits = names ? index.nameHits(q) : nil
        var picked: [Int] = []
        var personKeys: [Int32] = []
        scan: for p in 0..<people.count {
            if !perNumber && shownContacts.contains(Int32(p)) { continue }
            let nameHit = nameHits?[p] ?? false
            if !nameHit && !numbers { continue }
            let phones = Int(index.phoneStarts[p])..<Int(index.phoneStarts[p + 1])
            picked.removeAll(keepingCapacity: true)
            personKeys.removeAll(keepingCapacity: true)
            for j in phones {
                let id = index.phoneKeys[j]
                guard id >= 0, !shown[Int(id)], !personKeys.contains(id) else { continue }
                personKeys.append(id)
                if nameHit || index.numberMatches(id, q) { picked.append(j - phones.lowerBound) }
            }
            let contact = people[p]
            if perNumber {
                for j in picked {
                    shown[Int(index.phoneKeys[phones.lowerBound + j])] = true
                    let phone = contact.phones[j]
                    out.append(ContactResult(kind: .contact, number: phone.number, name: contact.name, label: phone.label, contactId: contact.id))
                    if out.count >= most { break scan }
                }
            } else if nameHit || !picked.isEmpty {
                // The matching number, else the first number Link has a key for.
                var phone: ContactPhone?
                if numbers {
                    for j in phones where index.phoneKeys[j] >= 0 && index.numberMatches(index.phoneKeys[j], q) {
                        phone = contact.phones[j - phones.lowerBound]
                        break
                    }
                }
                if phone == nil, let first = picked.first { phone = contact.phones[first] }
                if phone == nil, let j = phones.first(where: { index.phoneKeys[$0] >= 0 }) { phone = contact.phones[j - phones.lowerBound] }
                let chosen = phone ?? contact.phones[0]
                for j in phones where index.phoneKeys[j] >= 0 { shown[Int(index.phoneKeys[j])] = true }
                out.append(ContactResult(kind: .contact, number: chosen.number, name: contact.name, label: chosen.label, contactId: contact.id))
                if out.count >= most { break scan }
            }
        }
        if out.count >= most { return out }

        guard numbers else { return out }
        for r in recent {
            // A contact's number isn't suggested as a number.
            guard let key = ContactNumber.key(r.number), keyIds[key] == nil, !shownOther.contains(key), q.matchesKey(key) else { continue }
            shownOther.insert(key)
            out.append(ContactResult(kind: .number, number: r.number))
            if out.count >= most { return out }
        }
        return out
    }
}

/// What search reads for each contact, in `ContactNames.people`'s order, in a few flat
/// arrays: the folded names one after the other, every word start sorted by its text, each
/// number's key (by its number in the index) and every key's digits.
///
/// A name prefix is a binary search in the sorted word starts (C-Indexed). Walking each
/// name's word starts instead (C-Flat) built a little faster but searched slower in the
/// release benchmarks, for every query, and a search runs on the main thread at each
/// keystroke while the index is built off it.
final class ContactSearchIndex: Sendable {
    /// The folded names, one after the other (UTF-8); person `p` is
    /// `names[nameStarts[p]..<nameStarts[p + 1]]`.
    let names: [UInt8]
    let nameStarts: [Int32]
    /// Each person's numbers (as `ContactPerson.phones`): the key's number, or -1.
    let phoneKeys: [Int32]
    let phoneStarts: [Int32]
    /// Each key's digits without the `+`, and whether it is Dutch (`+31…`).
    let keyDigits: [UInt8]
    let keyDigitStarts: [Int32]
    let keyDutch: [Bool]
    /// Every word start (an offset into `names`) sorted by the folded text from there to
    /// the end of the name, and whose name each is.
    let sortedWords: [Int32]
    let sortedWordPeople: [Int32]

    static let empty = ContactSearchIndex(folds: [], phoneKeys: [], keys: [:])

    init(folds: [[UInt8]], phoneKeys: [[Int32]], keys: [String: Int32]) {
        var names: [UInt8] = []
        var nameStarts: [Int32] = [0]
        var words: [Int32] = []
        var wordPeople: [Int32] = []
        names.reserveCapacity(folds.reduce(0) { $0 + $1.count })
        nameStarts.reserveCapacity(folds.count + 1)
        for (p, folded) in folds.enumerated() {
            let base = Int32(names.count)
            names.append(contentsOf: folded)
            nameStarts.append(Int32(names.count))
            let before = words.count
            var starts: [Int32] = []
            folded.withUnsafeBufferPointer { UTF8Scalars.wordStarts($0, into: &starts) }
            for s in starts { words.append(base + s) }
            wordPeople.append(contentsOf: repeatElement(Int32(p), count: words.count - before))
        }
        var flatKeys: [Int32] = []
        var phoneStarts: [Int32] = [0]
        for keys in phoneKeys {
            flatKeys.append(contentsOf: keys)
            phoneStarts.append(Int32(flatKeys.count))
        }
        var digits: [UInt8] = []
        var digitStarts = [Int32](repeating: 0, count: keys.count + 1)
        var dutch = [Bool](repeating: false, count: keys.count)
        var byId = [String](repeating: "", count: keys.count)
        for (key, id) in keys { byId[Int(id)] = key }
        for (id, key) in byId.enumerated() {
            var k = Array(key.utf8)
            let plus = k.first == 0x2B
            if plus { k.removeFirst() }
            dutch[id] = plus && k.count >= 2 && k[0] == 0x33 && k[1] == 0x31
            digits.append(contentsOf: k)
            digitStarts[id + 1] = Int32(digits.count)
        }
        self.names = names
        self.nameStarts = nameStarts
        self.phoneKeys = flatKeys
        self.phoneStarts = phoneStarts
        keyDigits = digits
        keyDigitStarts = digitStarts
        keyDutch = dutch
        let ends = nameStarts
        let sorted = names.withUnsafeBufferPointer { n -> [Int] in
            Array(words.indices).sorted { a, b in
                Self.compare(n, words[a], ends[Int(wordPeople[a]) + 1], n, words[b], ends[Int(wordPeople[b]) + 1]) < 0
            }
        }
        sortedWords = sorted.map { words[$0] }
        sortedWordPeople = sorted.map { wordPeople[$0] }
    }

    /// Lexicographic order of `a[from..<to]` and `b[from..<to]`.
    @inline(__always)
    static func compare(
        _ a: UnsafeBufferPointer<UInt8>, _ aFrom: Int32, _ aTo: Int32, _ b: UnsafeBufferPointer<UInt8>, _ bFrom: Int32, _ bTo: Int32
    ) -> Int {
        let la = Int(aTo - aFrom), lb = Int(bTo - bFrom)
        let n = min(la, lb)
        if n > 0 {
            let c = memcmp(a.baseAddress! + Int(aFrom), b.baseAddress! + Int(bFrom), n)
            if c != 0 { return Int(c) }
        }
        return la - lb
    }

    /// Which people's names the query starts a word of (`ContactSearch.searchName`).
    func nameHits(_ q: SearchQuery) -> [Bool] {
        var hits = [Bool](repeating: false, count: nameStarts.count - 1)
        let qn = q.folded.count
        guard qn > 0 else { return hits }
        names.withUnsafeBufferPointer { n in
            q.folded.withUnsafeBufferPointer { qb in
                guard let base = n.baseAddress, let qBase = qb.baseAddress else { return }
                // The first word start whose text from there isn't below the query, then
                // every one that starts with it.
                var lo = 0, hi = sortedWords.count
                while lo < hi {
                    let mid = (lo + hi) / 2
                    let start = sortedWords[mid]
                    let end = nameStarts[Int(sortedWordPeople[mid]) + 1]
                    if Self.compare(n, start, end, qb, 0, Int32(qn)) < 0 { lo = mid + 1 } else { hi = mid }
                }
                while lo < sortedWords.count {
                    let start = Int(sortedWords[lo])
                    let person = Int(sortedWordPeople[lo])
                    guard start + qn <= Int(nameStarts[person + 1]), memcmp(base + start, qBase, qn) == 0 else { break }
                    hits[person] = true
                    lo += 1
                }
            }
        }
        return hits
    }

    /// `ContactSearch.searchNumber` for key number `id`.
    @inline(__always)
    func numberMatches(_ id: Int32, _ q: SearchQuery) -> Bool {
        let from = Int(keyDigitStarts[Int(id)]), to = Int(keyDigitStarts[Int(id) + 1])
        return keyDigits.withUnsafeBufferPointer { d in
            q.matchesDigits(UnsafeBufferPointer(rebasing: d[from..<to]), dutch: keyDutch[Int(id)])
        }
    }
}

/// A process-wide counter for `ContactNames.revision`.
private final class RevisionCounter: @unchecked Sendable {
    private let lock = NSLock()
    private var value: UInt64 = 0

    func next() -> UInt64 {
        lock.lock()
        defer { lock.unlock() }
        value += 1
        return value
    }
}

/// The phone's own address book, read-only (`CNContactStore` in the app, a fake in tests).
/// Nothing about contacts leaves the phone, is written to disk or is logged.
@MainActor
public protocol ContactDirectory: AnyObject, Sendable {
    /// The index changed (built, rebuilt, or dropped).
    var onChange: (@MainActor (ContactNames) -> Void)? { get set }
    /// The current index; empty without access or before it is built.
    var names: ContactNames { get }
    /// True once the index has been built with access (it may still be empty).
    var indexed: Bool { get }
    /// One number, without the index, off the main thread: the name for a call that a VoIP
    /// push launched the app for, looked up after the call was reported to CallKit.
    func lookup(_ number: String) async -> ContactMatch?
    /// A contact's photo as the address book keeps its thumbnail (JPEG or PNG data), read off
    /// the main thread when a screen first shows the contact; nil without access or a photo.
    func thumbnail(contactId: String) async -> Data?
    /// The first name of the contact with this number, without the index, off the main thread
    /// (a call that a VoIP push launched the app for, sent to the assistant); nil for none.
    func givenName(_ number: String) async -> String?
    /// Builds or rebuilds the index off the main thread (with access).
    func refresh()
    /// Sign-out: drops the index.
    func clear()
}

extension ContactDirectory {
    /// No photos unless the directory has them.
    public func thumbnail(contactId: String) async -> Data? { nil }
    /// No first names unless the directory has them.
    public func givenName(_ number: String) async -> String? { nil }
}

/// No address book: Link shows numbers only.
@MainActor
public final class NoContacts: ContactDirectory {
    public var onChange: (@MainActor (ContactNames) -> Void)?
    public var names: ContactNames { .none }
    public var indexed: Bool { false }
    public init() {}
    public func lookup(_ number: String) async -> ContactMatch? { nil }
    public func refresh() {}
    public func clear() {}
}

/// The texts around a contact's name.
public enum ContactText {
    /// A number from anywhere (an address book's `+31 (0)10 …`, E.164) in the Dutch
    /// format: "010 123 4567", "Voicemail" for 1233.
    public static func number(_ raw: String) -> String {
        PhoneFormat.display(ContactNumber.dialable(raw))
    }

    /// The number under a contact's name: "06 1234 5678 · Mobile". Without a label from
    /// the address book, the number's kind ("Mobile", "Landline") if it has one.
    public static func numberLine(_ number: String, label: String?) -> String {
        let label = label.flatMap { $0.isEmpty ? nil : $0 } ?? PhoneFormat.kindLabel(number)
        return [PhoneFormat.display(number), label].compactMap { $0 }.joined(separator: " · ")
    }

    /// The address book's label as shown: a label in lower case gets a capital ("mobile" →
    /// "Mobile", "home fax" → "Home fax"); one with capitals stays as written ("iPhone").
    public static func label(_ raw: String?) -> String? {
        guard let raw = raw?.trimmingCharacters(in: .whitespaces), let first = raw.first else { return nil }
        if raw.contains(where: \.isUppercase) { return raw }
        return first.uppercased() + raw.dropFirst()
    }
}
