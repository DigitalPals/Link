import Foundation
@testable import LinkKit

// The rules as they were before their fast paths (commit 83b1e0d), kept word for word as the
// reference that `FastPathParityTests` checks the new code against. Only the names differ.

/// The old `SearchFold`: one `String` per scalar run, `Unicode.Scalar` properties for every
/// character.
enum LegacyFold {
    static func fold(_ text: String) -> String {
        String(String.UnicodeScalarView(scalars(text)))
    }

    static func scalars(_ text: String) -> [Unicode.Scalar] {
        var out: [Unicode.Scalar] = []
        var space = false
        for r in text.unicodeScalars {
            if r.properties.isWhitespace {
                space = true
                continue
            }
            if r.value >= 0x300 && r.value <= 0x36F { continue }
            if space && !out.isEmpty { out.append(" ") }
            space = false
            let folded = simpleLower(simpleUpper(r))
            if let base = table[folded] {
                out.append(contentsOf: base.unicodeScalars)
            } else {
                out.append(folded)
            }
        }
        return out
    }

    static func simpleUpper(_ r: Unicode.Scalar) -> Unicode.Scalar {
        let upper = r.properties.uppercaseMapping.unicodeScalars
        return upper.count == 1 ? upper.first! : r
    }

    static func simpleLower(_ r: Unicode.Scalar) -> Unicode.Scalar {
        r.properties.lowercaseMapping.unicodeScalars.first ?? r
    }

    static func wordScalar(_ s: Unicode.Scalar) -> Bool {
        switch s.properties.generalCategory {
        case .uppercaseLetter, .lowercaseLetter, .titlecaseLetter, .modifierLetter, .otherLetter, .decimalNumber: true
        default: false
        }
    }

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
}

/// The old `ContactNumber.key`, on an array of scalars.
enum LegacyKey {
    static func key(_ raw: String) -> String? {
        var s = Array(raw.unicodeScalars)
        if s.count >= 4, asciiLower(s[0]) == "t", asciiLower(s[1]) == "e", asciiLower(s[2]) == "l", s[3] == ":" {
            s.removeFirst(4)
        }
        for i in s.indices {
            if i + 3 <= s.count, asciiLower(s[i]) == "e", asciiLower(s[i + 1]) == "x", asciiLower(s[i + 2]) == "t" {
                s.removeSubrange(i...)
                break
            }
            if ",;pPwWxX".unicodeScalars.contains(s[i]) {
                s.removeSubrange(i...)
                break
            }
        }
        var out = ""
        for c in s {
            if ContactNumber.separator(c.value) { continue }
            if c.value >= 0x30 && c.value <= 0x39 {
                out.unicodeScalars.append(c)
            } else if c == "+" && out.isEmpty {
                out.append("+")
            } else {
                return nil
            }
        }
        if out.hasPrefix("00") { out = "+" + out.dropFirst(2) }
        let chars = Array(out)
        if chars.count >= 5, out.hasPrefix("+310") {
            out = "+31" + out.dropFirst(4)
        } else if chars.count >= 2, chars[0] == "0", chars[1] >= "1", chars[1] <= "9" {
            out = "+31" + out.dropFirst()
        }
        let digits = out.hasPrefix("+") ? out.count - 1 : out.count
        guard digits >= 3, digits <= 15 else { return nil }
        return out
    }

    private static func asciiLower(_ c: Unicode.Scalar) -> Unicode.Scalar {
        (c.value >= 0x41 && c.value <= 0x5A) ? Unicode.Scalar(c.value + 0x20)! : c
    }
}

/// The old `ContactNames`: dictionaries by key and id, people sorted by folding each name
/// again on every comparison.
struct LegacyNames {
    private var byKey: [String: ContactMatch]
    private var idByKey: [String: String]
    private var byId: [String: ContactPerson]
    private(set) var people: [ContactPerson]

    init(_ cards: [ContactCard]) {
        var best: [String: (rank: (Int, String, String), match: ContactMatch, id: String)] = [:]
        var people: [ContactPerson] = []
        var byId: [String: ContactPerson] = [:]
        for card in cards {
            let name = card.name.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !name.isEmpty else { continue }
            let rank = (card.starred ? 0 : 1, name.lowercased(), card.id)
            for phone in card.phones {
                guard let key = LegacyKey.key(phone.number) else { continue }
                if let cur = best[key], cur.rank <= rank { continue }
                best[key] = (rank, ContactMatch(name: name, label: phone.label), card.id)
            }
            let phones = card.phones.filter { !$0.number.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }
            guard !phones.isEmpty, byId[card.id] == nil else { continue }
            let person = ContactPerson(id: card.id, name: name, givenName: card.givenName, phones: phones, hasPhoto: card.hasPhoto)
            byId[card.id] = person
            people.append(person)
        }
        byKey = best.mapValues(\.match)
        idByKey = best.mapValues(\.id)
        self.byId = byId
        self.people = people.sorted(by: Self.sortedBefore)
    }

    var count: Int { byKey.count }

    func match(_ number: String?) -> ContactMatch? {
        guard let number, let key = LegacyKey.key(number) else { return nil }
        return byKey[key]
    }

    func person(for number: String?) -> ContactPerson? {
        guard let number, let key = LegacyKey.key(number), let id = idByKey[key] else { return nil }
        return byId[id]
    }

    func person(id: String) -> ContactPerson? { byId[id] }

    static func section(of name: String) -> String {
        guard let first = LegacyFold.fold(name).unicodeScalars.first(where: { !CharacterSet.whitespaces.contains($0) }) else { return "#" }
        if first.value >= 0x61 && first.value <= 0x7A { return String(Character(first)).uppercased() }
        return "#"
    }

    static func sortedBefore(_ a: ContactPerson, _ b: ContactPerson) -> Bool {
        let sa = section(of: a.name), sb = section(of: b.name)
        if sa != sb { return sa == "#" ? false : (sb == "#" ? true : sa < sb) }
        let fa = LegacyFold.fold(a.name), fb = LegacyFold.fold(b.name)
        if fa != fb { return fa < fb }
        if a.name != b.name { return a.name < b.name }
        return a.id < b.id
    }
}

/// The old `ContactSearch`: the query folded again for every name, keys worked out again for
/// every number.
enum LegacySearch {
    static func searchName(_ query: String, _ name: String) -> Bool {
        let q = LegacyFold.scalars(query)
        guard !q.isEmpty else { return false }
        let n = LegacyFold.scalars(name)
        guard n.count >= q.count else { return false }
        for i in 0...(n.count - q.count) where i == 0 || !LegacyFold.wordScalar(n[i - 1]) {
            if Array(n[i..<(i + q.count)]) == q { return true }
        }
        return false
    }

    static func searchNumber(_ query: String, _ contactKey: String) -> Bool {
        var q = query.unicodeScalars.filter { $0.value >= 0x30 && $0.value <= 0x39 }.map(Character.init)
        if q.count >= 2, q[0] == "0", q[1] == "0" { q.removeFirst(2) }
        guard q.count >= 2 else { return false }
        let needle = String(q)
        let plus = contactKey.hasPrefix("+")
        let digits = plus ? String(contactKey.dropFirst()) : contactKey
        guard !digits.isEmpty, digits.unicodeScalars.allSatisfy({ $0.value >= 0x30 && $0.value <= 0x39 }) else { return false }
        if digits.contains(needle) { return true }
        if plus, digits.hasPrefix("31") { return ("0" + digits.dropFirst(2)).contains(needle) }
        return false
    }

    static func matches(_ query: String, number: String) -> Bool {
        guard let key = LegacyKey.key(number) else { return false }
        return searchNumber(query, key)
    }

    static func find(_ query: String, name: String?, number: String?) -> Bool {
        guard !query.allSatisfy(\.isWhitespace) else { return true }
        if let name, searchName(query, name) { return true }
        if let number, matches(query, number: number) { return true }
        return false
    }

    static func recentNumbers(history: [HistoryEntry], messages: [SMSMessage]) -> [RecentNumber] {
        var all: [RecentNumber] = []
        for e in history {
            guard let n = e.remote.shownNumber, let at = Timestamp.parse(e.startedAt) else { continue }
            all.append(RecentNumber(number: n, at: at))
        }
        for m in messages {
            guard let at = Timestamp.parse(m.createdAt) else { continue }
            all.append(RecentNumber(number: m.peer, at: at))
        }
        var seen = Set<String>()
        return all
            .sorted { $0.at != $1.at ? $0.at > $1.at : $0.number < $1.number }
            .filter { r in LegacyKey.key(r.number).map { seen.insert($0).inserted } ?? false }
    }

    static func search(
        _ query: String, favourites: [String], names: LegacyNames, recent: [RecentNumber], byName: Bool = true, perNumber: Bool = false
    ) -> [ContactResult] {
        var out: [ContactResult] = []
        var shownKeys = Set<String>()
        var shownContacts = Set<String>()
        for f in favourites {
            guard let key = LegacyKey.key(f), !shownKeys.contains(key) else { continue }
            let person = names.person(for: f)
            let match = names.match(f)
            let hit = searchNumber(query, key) || (byName && match.map { searchName(query, $0.name) } == true)
            guard hit else { continue }
            shownKeys.insert(key)
            if let person { shownContacts.insert(person.id) }
            out.append(ContactResult(kind: .favourite, number: f, name: match?.name, label: match?.label, contactId: person?.id))
        }
        for person in names.people {
            if !perNumber && shownContacts.contains(person.id) { continue }
            let nameHit = byName && searchName(query, person.name)
            var phones: [ContactPhone] = []
            var keys = Set<String>()
            for phone in person.phones {
                guard let key = LegacyKey.key(phone.number), !shownKeys.contains(key), keys.insert(key).inserted else { continue }
                if nameHit || searchNumber(query, key) { phones.append(phone) }
            }
            if perNumber {
                for phone in phones {
                    shownKeys.insert(LegacyKey.key(phone.number)!)
                    out.append(ContactResult(kind: .contact, number: phone.number, name: person.name, label: phone.label, contactId: person.id))
                }
            } else if nameHit || !phones.isEmpty {
                let numberHit = person.phones.first { p in LegacyKey.key(p.number).map { searchNumber(query, $0) } == true }
                let phone = numberHit ?? phones.first ?? person.phones.first { LegacyKey.key($0.number) != nil } ?? person.phones[0]
                person.phones.compactMap { LegacyKey.key($0.number) }.forEach { shownKeys.insert($0) }
                out.append(ContactResult(kind: .contact, number: phone.number, name: person.name, label: phone.label, contactId: person.id))
            }
        }
        for r in recent {
            guard let key = LegacyKey.key(r.number), !shownKeys.contains(key), names.match(r.number) == nil, searchNumber(query, key) else { continue }
            shownKeys.insert(key)
            out.append(ContactResult(kind: .number, number: r.number))
        }
        return out
    }

    static func nameRange(_ query: String, in name: String) -> Range<String.Index>? {
        let q = LegacyFold.scalars(query)
        guard !q.isEmpty else { return nil }
        var folded: [Unicode.Scalar] = []
        var owner: [String.Index] = []
        for i in name.indices {
            let ch = name[i]
            if ch.unicodeScalars.allSatisfy(\.properties.isWhitespace) {
                if let last = folded.last, last != " " {
                    folded.append(" ")
                    owner.append(i)
                }
                continue
            }
            for s in LegacyFold.scalars(String(ch)) {
                folded.append(s)
                owner.append(i)
            }
        }
        guard folded.count >= q.count else { return nil }
        for i in 0...(folded.count - q.count) where i == 0 || !LegacyFold.wordScalar(folded[i - 1]) {
            guard Array(folded[i..<(i + q.count)]) == q else { continue }
            let start = owner[i]
            let end = name.index(after: owner[i + q.count - 1])
            return start..<end
        }
        return nil
    }
}

/// The old `DeleteBook`'s lists and lookups, without the store: every `hides` walks the lists.
struct LegacyDeletes {
    var items = DeletedItems()

    func hides(call id: String) -> Bool {
        items.pendingCalls.contains(id) || items.hiddenCalls.contains(id)
    }

    func hides(_ m: SMSMessage, createdAt: Date) -> Bool {
        if items.pendingMessages.contains(m.messageId) || items.hiddenMessages.contains(m.messageId) { return true }
        let cut = { (c: DeletedConversation) in c.peer == m.peer && createdAt <= c.upTo }
        return items.pendingConversations.contains(where: cut) || items.hiddenConversations.contains(where: cut)
    }

    mutating func deleteCalls(_ ids: [String]) { Self.add(ids, to: &items.pendingCalls) }

    mutating func settleCalls(_ ids: [String]) {
        items.pendingCalls.removeAll(where: Set(ids).contains)
        Self.add(ids, to: &items.hiddenCalls)
    }

    mutating func pruneCalls(listed: Set<String>) {
        items.pendingCalls.removeAll { !listed.contains($0) }
        items.hiddenCalls.removeAll { !listed.contains($0) }
    }

    mutating func deleteMessages(_ ids: [String]) { Self.add(ids, to: &items.pendingMessages, cap: DeletedItems.messageCap) }

    mutating func settleMessages(_ ids: [String]) {
        items.pendingMessages.removeAll(where: Set(ids).contains)
        Self.add(ids, to: &items.hiddenMessages, cap: DeletedItems.messageCap)
    }

    mutating func pruneMessages(listed: [SMSEntry]) {
        let ids = Set(listed.map(\.id))
        func stillListed(_ c: DeletedConversation) -> Bool {
            listed.contains { $0.message.peer == c.peer && $0.createdAt <= c.upTo }
        }
        items.pendingMessages.removeAll { !ids.contains($0) }
        items.hiddenMessages.removeAll { !ids.contains($0) }
        items.pendingConversations.removeAll { !stillListed($0) }
        items.hiddenConversations.removeAll { !stillListed($0) }
    }

    private static func add<T: Equatable>(_ values: [T], to list: inout [T], cap: Int = DeletedItems.cap) {
        for v in values where !list.contains(v) { list.append(v) }
        if list.count > cap { list.removeFirst(list.count - cap) }
    }
}

/// `Pins.subjectPublicKeyInfo` as it was (copying each level into a new array).
enum LegacyPins {
    static func subjectPublicKeyInfo(certificateDER der: [UInt8]) -> [UInt8]? {
        var reader = LegacyDER(der)
        guard let cert = reader.next(), cert.tag == 0x30 else { return nil }
        var certBody = LegacyDER(Array(der[cert.content]))
        guard let tbs = certBody.next(), tbs.tag == 0x30 else { return nil }
        let tbsBytes = Array(der[cert.content])[tbs.content]
        var fields = LegacyDER(Array(tbsBytes))
        var element = fields.next()
        if element?.tag == 0xA0 { element = fields.next() } // explicit version
        // serialNumber, signature, issuer, validity, subject
        let expected: [UInt8] = [0x02, 0x30, 0x30, 0x30, 0x30]
        for tag in expected {
            guard let e = element, e.tag == tag else { return nil }
            element = fields.next()
        }
        guard let spki = element, spki.tag == 0x30 else { return nil }
        return Array(Array(tbsBytes)[spki.whole])
    }
}

struct LegacyDER {
    struct Element {
        var tag: UInt8
        /// Range of the contents within the reader's bytes.
        var content: Range<Int>
        /// Range of tag, length and contents.
        var whole: Range<Int>
    }

    private let bytes: [UInt8]
    private var offset = 0

    init(_ bytes: [UInt8]) { self.bytes = bytes }

    mutating func next() -> Element? {
        let start = offset
        guard offset + 2 <= bytes.count else { return nil }
        let tag = bytes[offset]
        // Multi-byte tags (low five bits all set) don't occur in the fields read here.
        if tag & 0x1F == 0x1F { return nil }
        var length = Int(bytes[offset + 1])
        offset += 2
        if length & 0x80 != 0 {
            let count = length & 0x7F
            guard count >= 1, count <= 4, offset + count <= bytes.count else { return nil }
            length = 0
            for _ in 0..<count {
                length = (length << 8) | Int(bytes[offset])
                offset += 1
            }
        }
        guard length >= 0, offset + length <= bytes.count else { return nil }
        let content = offset..<(offset + length)
        offset += length
        return Element(tag: tag, content: content, whole: start..<offset)
    }
}
