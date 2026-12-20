import Foundation

/// Why a favourites change can't be made.
public enum FavouriteRefusal: Error, Sendable, Equatable {
    /// Link can't call the number (the keypad's reason).
    case number(NumberRefusal)
    /// The number is a favourite already.
    case duplicate
    /// 24 favourites already.
    case full

    public var message: String {
        switch self {
        case .number(let refusal): refusal.message
        case .duplicate: "That number is a favourite already."
        case .full: "Favourites are full: \(FavouritesRules.maxCount) numbers at most."
        }
    }
}

/// A list `PUT /v1/favourites` would refuse: the 422's code and field, as the server
/// answers it (`contract.ValidateFavourites`).
public struct FavouritesError: Error, Sendable, Equatable {
    /// `invalid_field` or a `number_*` code.
    public var code: String
    /// `favourites` (too many) or `favourites[i].number`.
    public var field: String

    public init(code: String, field: String) {
        self.code = code
        self.field = field
    }

    /// What it means for a change on this phone.
    public var refusal: FavouriteRefusal {
        if let number = NumberRefusal(code: code) { return .number(number) }
        return field == FavouritesRules.listField ? .full : .duplicate
    }
}

/// One change to the favourites, as a person makes it. After a `409 favourites_changed`
/// the same change is made again on the list the other phone left.
public enum FavouriteChange: Sendable, Equatable {
    /// Adds a number (as typed or shown) at the end.
    case add(String)
    case remove(String)
    /// Moves a favourite to `to` (its index in the list after the move).
    case move(String, to: Int)
}

/// A favourite as the Contacts tab shows it.
public struct FavouriteTile: Sendable, Equatable, Identifiable, Hashable {
    public var id: String { number }
    /// E.164.
    public var number: String
    /// "Anna", "Anna · Work" when Anna has several favourite numbers, else "06 1234 5678".
    public var label: String
    /// The contact's whole name; nil for a number that isn't a contact.
    public var name: String?
    public var contactId: String?
    /// The number's label in the address book.
    public var numberLabel: String?

    public init(number: String, label: String, name: String? = nil, contactId: String? = nil, numberLabel: String? = nil) {
        self.number = number
        self.label = label
        self.name = name
        self.contactId = contactId
        self.numberLabel = numberLabel
    }
}

/// A number Add favourite suggests, with how often it was called or texted.
public struct SuggestedFavourite: Sendable, Equatable, Identifiable {
    public var id: String { number }
    /// E.164.
    public var number: String
    public var calls: Int
    public var texts: Int

    public init(number: String, calls: Int, texts: Int) {
        self.number = number
        self.calls = calls
        self.texts = texts
    }

    /// "8 calls and texts", "3 calls", "1 text".
    public var activity: String {
        switch (calls, texts) {
        case (0, let t): t == 1 ? "1 text" : "\(t) texts"
        case (let c, 0): c == 1 ? "1 call" : "\(c) calls"
        default: "\(calls + texts) calls and texts"
        }
    }
}

/// The favourites' rules (contract 4.8; the Go tests, Android and these rules all run
/// server/callsvc/contract/testdata/favourites_rules.json): numbers Link can call, each
/// once, at most 24, kept in E.164.
public enum FavouritesRules {
    public static let maxCount = 24
    /// Days of calls and texts Add favourite's suggestions count.
    public static let suggestionDays = 30
    public static let suggestionCount = 5

    /// The field of a 422 about the whole list.
    public static let listField = "favourites"

    /// The field of a 422 about entry `i`.
    public static func numberField(_ i: Int) -> String { "favourites[\(i)].number" }

    /// A port of `contract.ValidateFavourites` (vectors in
    /// server/callsvc/contract/testdata/favourites_rules.json): the list as the server would
    /// store it, every number as `NormalizeOutbound` gives it, or the server's 422. In this
    /// order: more than 24 entries is `invalid_field` on `favourites`; then for each entry,
    /// a number a call would refuse gets that `number_*` code and a number equal to an
    /// earlier one's after normalising gets `invalid_field`, both on `favourites[i].number`.
    public static func validate(_ numbers: [String]) -> Result<[String], FavouritesError> {
        if numbers.count > maxCount { return .failure(FavouritesError(code: "invalid_field", field: listField)) }
        var out: [String] = []
        var seen = Set<String>()
        for (i, raw) in numbers.enumerated() {
            switch NumberRules.normalizeOutbound(raw) {
            case .refused(let refusal):
                return .failure(FavouritesError(code: refusal.rawValue, field: numberField(i)))
            case .allowed(let n):
                guard seen.insert(n).inserted else { return .failure(FavouritesError(code: "invalid_field", field: numberField(i))) }
                out.append(n)
            }
        }
        return .success(out)
    }

    /// A number from anywhere in Link (the keypad, Recents, a contact's `+31 (0)6 …`) in the
    /// form the server keeps: E.164 (or `1233`), or why it can't be a favourite. A contact's
    /// number is sent in its dialable form, as a call to it is.
    public static func normalize(_ raw: String) -> Result<String, FavouriteRefusal> {
        switch NumberRules.normalizeOutbound(ContactNumber.dialable(raw)) {
        case .allowed(let e164): .success(e164)
        case .refused(let refusal): .failure(.number(refusal))
        }
    }

    /// Only numbers Link may call can be favourites.
    public static func canStar(_ number: String) -> Bool {
        if case .success = normalize(number) { return true }
        return false
    }

    /// What's wrong with a whole list, checked before it's sent (`validate`): nil when the
    /// server would take it.
    public static func check(_ numbers: [String]) -> FavouriteRefusal? {
        switch validate(numbers) {
        case .success: nil
        case .failure(let e): e.refusal
        }
    }

    /// The list after `change`. Made again on a list another phone changed, a change that
    /// is already there (the number added or removed meanwhile) leaves the list as it is.
    public static func apply(_ change: FavouriteChange, to list: [String]) -> Result<[String], FavouriteRefusal> {
        switch change {
        case .add(let raw):
            let e164: String
            switch normalize(raw) {
            case .failure(let refusal): return .failure(refusal)
            case .success(let n): e164 = n
            }
            if list.contains(e164) { return .success(list) }
            if list.count >= maxCount { return .failure(.full) }
            return .success(list + [e164])
        case .remove(let raw):
            let e164 = (try? normalize(raw).get()) ?? raw
            return .success(list.filter { $0 != e164 && $0 != raw })
        case .move(let raw, let to):
            let e164 = (try? normalize(raw).get()) ?? raw
            guard let from = list.firstIndex(where: { $0 == e164 || $0 == raw }) else { return .success(list) }
            var out = list
            let n = out.remove(at: from)
            out.insert(n, at: min(max(0, to), out.count))
            return .success(out)
        }
    }

    /// `apply` for SwiftUI's `onMove`: the favourite that moved and where it ends up.
    public static func move(_ list: [String], fromOffsets source: IndexSet, toOffset destination: Int) -> FavouriteChange? {
        guard let from = source.first, list.indices.contains(from) else { return nil }
        let to = from < destination ? destination - 1 : destination
        guard to != from else { return nil }
        return .move(list[from], to: to)
    }

    /// The tiles: the contact's first name (else its name, else the number); a contact with
    /// several favourite numbers gets " · label" on each ("Anna · Work").
    public static func tiles(_ numbers: [String], names: ContactNames) -> [FavouriteTile] {
        var perContact: [String: Int] = [:]
        for n in numbers {
            if let id = names.person(for: n)?.id { perContact[id, default: 0] += 1 }
        }
        return numbers.map { n in
            guard let person = names.person(for: n), let match = names.match(n) else {
                return FavouriteTile(number: n, label: PhoneFormat.display(n))
            }
            var label = person.shortName
            if (perContact[person.id] ?? 0) > 1 {
                let kind = match.label ?? PhoneFormat.kindLabel(n) ?? PhoneFormat.display(n)
                label += " · \(kind)"
            }
            return FavouriteTile(number: n, label: label, name: match.name, contactId: person.id, numberLabel: match.label)
        }
    }

    /// Add favourite's suggestions: the numbers with the most calls and texts in the last 30
    /// days (both directions, every phone) that Link may call and that aren't favourites,
    /// at most five. Ties: the one called or texted last first.
    public static func suggested(
        history: [HistoryEntry], messages: [SMSMessage], favourites: [String], now: Date, limit: Int = suggestionCount
    ) -> [SuggestedFavourite] {
        let since = now.addingTimeInterval(-Double(suggestionDays) * 86_400)
        let favouriteKeys = Set(favourites.compactMap(ContactNumber.key))
        var tally: [String: (number: String, calls: Int, texts: Int, last: Date)] = [:]
        // Each way of writing a number is normalized once: a person's calls and texts repeat it.
        var resolved: [String: (e164: String, key: String)?] = [:]
        func resolve(_ raw: String) -> (e164: String, key: String)? {
            if let known = resolved[raw] { return known }
            var r: (e164: String, key: String)?
            if case .success(let e164) = normalize(raw), let key = ContactNumber.key(e164) { r = (e164, key) }
            resolved[raw] = .some(r)
            return r
        }
        func count(_ raw: String?, at: Date?, call: Bool) {
            guard let raw, let at, at >= since, at <= now, let (e164, key) = resolve(raw), !favouriteKeys.contains(key) else { return }
            var t = tally[key] ?? (e164, 0, 0, at)
            if call { t.calls += 1 } else { t.texts += 1 }
            t.last = max(t.last, at)
            tally[key] = t
        }
        for e in history { count(e.remote.shownNumber, at: Timestamp.parse(e.startedAt), call: true) }
        for m in messages { count(m.peer, at: Timestamp.parse(m.createdAt), call: false) }
        return tally.values
            .sorted { a, b in
                let x = a.calls + a.texts, y = b.calls + b.texts
                if x != y { return x > y }
                if a.last != b.last { return a.last > b.last }
                return a.number < b.number
            }
            .prefix(limit)
            .map { SuggestedFavourite(number: $0.number, calls: $0.calls, texts: $0.texts) }
    }
}

/// Add favourite's list of contacts' numbers (the screen in LinkUI shows them with a star).
public enum AddFavouriteRules {
    /// The contacts' numbers to list for `query`: without a query every contact's numbers
    /// (A–Z, a row per number), with one search's contacts (a row per matching number); only
    /// numbers Link may call (`FavouritesRules.canStar`), and each contact's number once (by
    /// contact key). The list without a query is made once per contacts index.
    public static func contacts(_ query: String, names: ContactNames) -> [ContactResult] {
        if SearchQuery(query).isBlank {
            if names.people.isEmpty { return [] }
            return names.starrableCache.get { starrable(allNumbers(names)) }
        }
        return starrable(ContactSearch.search(query, favourites: [], names: names, recent: [], perNumber: true))
    }

    /// Every contact's numbers, a row each, before filtering.
    static func allNumbers(_ names: ContactNames) -> [ContactResult] {
        names.people.flatMap { person in
            person.phones.map { ContactResult(kind: .contact, number: $0.number, name: person.name, label: $0.label, contactId: person.id) }
        }
    }

    /// The rows whose number can be a favourite, each contact's number (by key) once.
    static func starrable(_ results: [ContactResult]) -> [ContactResult] {
        var seen = Set<String>()
        // One answer per number as written: a number written the same way twice is checked once.
        var allowed: [String: String?] = [:]
        return results.filter { r in
            let dialable = r.dialable
            let key: String?
            if let known = allowed[dialable] {
                key = known
            } else {
                key = FavouritesRules.canStar(dialable) ? ContactNumber.key(dialable) : nil
                allowed[dialable] = .some(key)
            }
            guard let key else { return false }
            return seen.insert("\(r.contactId ?? "")|\(key)").inserted
        }
    }
}

/// Per-`ContactNames` lazy cache of the unfiltered Add Favourite contact list. Released when
/// the `ContactNames` instance is dropped (such as at sign-out).
final class StarrableCache: @unchecked Sendable {
    private let lock = NSLock()
    private var list: [ContactResult]?

    func get(_ build: () -> [ContactResult]) -> [ContactResult] {
        lock.lock()
        if let list {
            lock.unlock()
            return list
        }
        lock.unlock()
        let built = build()
        lock.lock()
        if let list {
            lock.unlock()
            return list
        }
        list = built
        lock.unlock()
        return built
    }
}
