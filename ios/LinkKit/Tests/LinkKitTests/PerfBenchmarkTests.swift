import Foundation
import XCTest
@testable import LinkKit

/// Real-world scale LinkKit benchmarks (1500 distinct contacts / ~2700 selective numbers,
/// 200 history entries, 1000 SMS messages across 40 peers, 24 favourites, 500 deleted ids + 100 deleted peers).
///
/// Runs as a fast smoke test during normal `fast-test`, and full release-mode benchmarks when `LINK_RUN_BENCH=1`.
final class PerfBenchmarkTests: XCTestCase {
    private var fullRun: Bool { ProcessInfo.processInfo.environment["LINK_RUN_BENCH"] == "1" }
    private let amsterdam = TimeZone(identifier: "Europe/Amsterdam")!
    private let now = Date(timeIntervalSince1970: 1796936400) // 2026-12-10T21:00:00Z
    private let selfDevice = "c4d5e6f7-0a1b-4c2d-8e3f-4a5b6c7d8e9f"

    // 31 first names x 53 last names = 1643 unique combinations (>1500 distinct names).
    private let firstNames = [
        "Anna", "Bram", "Émile", "Søren", "Zoë", "Femke", "Daan", "Eline",
        "Lucas", "Mila", "Noa", "René", "Chloé", "Ånne", "Jürgen", "François",
        "Anne-Jan", "Kees", "Lotte", "Thijs", "Saar", "Maud", "Stijn", "Hélène",
        "Pieter", "Tessa", "Ruben", "Iris", "Sander", "Nora", "Willem",
    ]
    private let lastNames = [
        "de Vries", "van den Berg", "Bakker", "Jansen", "O'Brien", "Visser",
        "Smit", "Meijer", "de Boer", "Mulder", "van Dijk", "Brouwer",
        "Anker", "Straße", "Dubois", "van der Meer", "Koster", "Hendriks",
        "Vermeer", "Kuipers", "Schouten", "Postma", "Kramer", "Bosman",
        "de Groot", "Hoekstra", "Peeters", "Willems", "Vos", "van Leeuwen",
        "Blom", "Prins", "Hermans", "Dekker", "van der Linden", "Kok",
        "Koning", "de Bruijn", "Gerritsen", "Verhoeven", "Scholten", "Timmer",
        "Sanders", "Molenaar", "de Wit", "Jacobs", "van Dam", "Veenstra",
        "Arends", "Baas", "Claassen", "Driessen", "Evers",
    ]

    private func buildCards(count: Int) -> [ContactCard] {
        var out: [ContactCard] = []
        out.reserveCapacity(count)
        for i in 1...count {
            let first = firstNames[(i - 1) % firstNames.count]
            let last = lastNames[((i - 1) / firstNames.count) % lastNames.count]
            let name = i % 50 == 0 ? "\(i) Taxi Service" : "\(first) \(last)"
            let b1 = 1000 + ((i * 73) % 9000)
            let b2 = 1000 + ((i * 197) % 9000)
            let mobile = i % 3 == 0
                ? String(format: "+31 6 %04d %04d", b1, b2)
                : String(format: "06 %04d %04d", b1, b2)
            var phones = [ContactPhone(mobile, label: "Mobile")]
            if i % 5 != 0 {
                let second = i % 15 == 0
                    ? String(format: "+49 151 %08d", 10000000 + i)
                    : String(format: "020 %03d %04d", 100 + ((i * 37) % 900), 1000 + ((i * 113) % 9000))
                phones.append(ContactPhone(second, label: i % 2 == 0 ? "Work" : "Home"))
            }
            out.append(ContactCard(id: "c-\(i)", name: name, givenName: first, starred: i <= 10, phones: phones))
        }
        return out
    }

    private func iso(_ d: Date) -> String { Timestamp.format(d) }

    private func buildHistory(count: Int) -> [HistoryEntry] {
        var out: [HistoryEntry] = []
        out.reserveCapacity(count)
        for i in 0..<count {
            let start = now.addingTimeInterval(-Double((i + 1) * 1800))
            let outcome: String
            switch i % 4 {
            case 0: outcome = "missed"
            case 1: outcome = "answered"
            case 2: outcome = "completed"
            default: outcome = "declined"
            }
            let dir = outcome == "completed" ? "outbound" : "inbound"
            let idx = (i % 40) + 1
            let num = String(format: "+316%04d%04d", 1000 + ((idx * 73) % 9000), 1000 + ((idx * 197) % 9000))
            out.append(HistoryEntry(
                callId: String(format: "30000000-0000-4000-8000-%012ld", count - i),
                direction: dir,
                outcome: outcome,
                endReason: outcome == "missed" ? "caller_cancelled" : "completed",
                device: outcome == "missed" ? "cleared" : "answered",
                handledBy: (outcome == "answered" || outcome == "completed") ? HandledBy(deviceId: selfDevice, name: "iPhone Duo") : nil,
                remote: RemoteParty(number: num, presentation: "allowed"),
                startedAt: iso(start),
                answeredAt: (outcome == "answered" || outcome == "completed") ? iso(start.addingTimeInterval(4)) : nil,
                endedAt: iso(start.addingTimeInterval(65))
            ))
        }
        return out
    }

    private func buildSMS(count: Int) -> [SMSMessage] {
        var out: [SMSMessage] = []
        out.reserveCapacity(count)
        for i in 0..<count {
            let at = now.addingTimeInterval(-Double((i + 1) * 900))
            let dir = i % 2 == 0 ? "inbound" : "outbound"
            let idx = (i % 40) + 1
            let peer = i % 25 == 0 ? "Odido"
                : String(format: "+316%04d%04d", 1000 + ((idx * 73) % 9000), 1000 + ((idx * 197) % 9000))
            out.append(SMSMessage(
                messageId: String(format: "40000000-0000-4000-8000-%012ld", count - i),
                direction: dir,
                status: dir == "inbound" ? "received" : "sent",
                peer: peer,
                body: "Message #\(i): see you around 19:30 at Centraal!",
                sentBy: dir == "outbound" ? HandledBy(deviceId: selfDevice, name: "iPhone Duo") : nil,
                createdAt: iso(at),
                updatedAt: iso(at)
            ))
        }
        return out
    }

    @discardableResult
    private func measureUs(_ name: String, warmup: Int, iters: Int, _ body: () -> Int) -> Int {
        let w = fullRun ? warmup : 1
        let n = fullRun ? iters : 1
        var expected = 0
        for _ in 0..<w { expected = body() }
        var samples: [Double] = []
        samples.reserveCapacity(n)
        for _ in 0..<n {
            let t0 = ContinuousClock.now
            let r = body()
            let elapsed = ContinuousClock.now - t0
            XCTAssertEqual(r, expected, name)
            let us = Double(elapsed.components.seconds) * 1_000_000.0 + Double(elapsed.components.attoseconds) / 1_000_000_000_000.0
            samples.append(us)
        }
        samples.sort()
        let median = samples[n / 2]
        let p95 = samples[Int(Double(n - 1) * 0.95)]
        if fullRun {
            print(String(format: "BENCH_IOS %-44s median=%9.1f us  p95=%9.1f us  res=%d", (name as NSString).utf8String!, median, p95, expected))
        }
        return expected
    }

    @MainActor
    func testIOSRealWorldBenchmarks() throws {
        let contactCount = fullRun ? 1500 : 60
        let historyCount = fullRun ? 200 : 20
        let smsCount = fullRun ? 1000 : 40

        let cards = buildCards(count: contactCount)
        let history = buildHistory(count: historyCount)
        let sms = buildSMS(count: smsCount)
        let smsEntries = sms.map(SMSEntry.init)
        let favourites = (1...24).map { idx in
            String(format: "+316%04d%04d", 1000 + ((idx * 73) % 9000), 1000 + ((idx * 197) % 9000))
        }
        var readUpTo: [String: Date] = [:]
        for idx in 1...40 {
            let p = String(format: "+316%04d%04d", 1000 + ((idx * 73) % 9000), 1000 + ((idx * 197) % 9000))
            readUpTo[p] = now.addingTimeInterval(-3600)
        }
        let baseline = now.addingTimeInterval(-86400)
        let seenUpTo = now.addingTimeInterval(-3600)

        var names = ContactNames(cards)
        measureUs("ContactNames.init(\(contactCount))", warmup: 3, iters: 15) {
            names = ContactNames(cards)
            return names.count
        }
        let allRawNumbers = cards.flatMap { $0.phones.map(\.number) }
        measureUs("ContactNumber.key(\(allRawNumbers.count)x)", warmup: 5, iters: 25) {
            var ok = 0
            for raw in allRawNumbers where ContactNumber.key(raw) != nil { ok += 1 }
            return ok
        }
        let recentNums = ContactSearch.recentNumbers(history: history, messages: sms)
        measureUs("ContactSearch.recentNumbers(200h+1000s)", warmup: 5, iters: 25) {
            ContactSearch.recentNumbers(history: history, messages: sms).count
        }
        measureUs("ContactSearch.search('a' 1-letter)", warmup: 5, iters: 25) {
            ContactSearch.search("a", favourites: favourites, names: names, recent: recentNums).count
        }
        measureUs("ContactSearch.search('an' 2-letter)", warmup: 5, iters: 25) {
            ContactSearch.search("an", favourites: favourites, names: names, recent: recentNums).count
        }
        measureUs("ContactSearch.search('de vr' multi)", warmup: 5, iters: 25) {
            ContactSearch.search("de vr", favourites: favourites, names: names, recent: recentNums).count
        }
        measureUs("ContactSearch.search('rene' accent)", warmup: 5, iters: 25) {
            ContactSearch.search("rene", favourites: favourites, names: names, recent: recentNums).count
        }
        measureUs("ContactSearch.search('0610' selective)", warmup: 5, iters: 25) {
            ContactSearch.search("0610", favourites: favourites, names: names, recent: recentNums).count
        }
        measureUs("ContactSearch.search('zzz' miss)", warmup: 5, iters: 25) {
            ContactSearch.search("zzz", favourites: favourites, names: names, recent: recentNums).count
        }
        measureUs("ContactSearch.highlight(100 rows)", warmup: 5, iters: 25) {
            var hits = 0
            for p in names.people.prefix(100) {
                if ContactSearch.highlight("an", in: p.name, isNumber: false) != nil { hits += 1 }
            }
            return hits
        }

        // The contact index is C-Indexed (a sorted list of every word start, binary
        // searched): it beat C-Flat (each name's word starts walked in order) on every query
        // above, for a slightly slower build off the main thread.
        // The keypad's 3 and "To"'s 8 suggestions: stopping at the limit against searching
        // everything and keeping the first ones (what the model did).
        measureUs("keypad '06' all then prefix(3)", warmup: 5, iters: 25) {
            Array(ContactSearch.search("06", favourites: favourites, names: names, recent: recentNums, byName: false, perNumber: true).prefix(3)).count
        }
        measureUs("keypad '06' limit 3", warmup: 5, iters: 25) {
            ContactSearch.search("06", favourites: favourites, names: names, recent: recentNums, byName: false, perNumber: true, limit: 3).count
        }
        measureUs("To 'an' all then prefix(8)", warmup: 5, iters: 25) {
            Array(ContactSearch.search("an", favourites: favourites, names: names, recent: recentNums, perNumber: true).prefix(8)).count
        }
        measureUs("To 'an' limit 8", warmup: 5, iters: 25) {
            ContactSearch.search("an", favourites: favourites, names: names, recent: recentNums, perNumber: true, limit: 8).count
        }
        // The code these replaced, in this run (LegacyRules.swift, from 83b1e0d).
        let legacyNames = LegacyNames(cards)
        measureUs("legacy LegacyNames.init(\(contactCount))", warmup: 2, iters: 9) { LegacyNames(cards).count }
        measureUs("legacy search('an')", warmup: 3, iters: 15) {
            LegacySearch.search("an", favourites: favourites, names: legacyNames, recent: recentNums).count
        }
        measureUs("legacy search('0610')", warmup: 3, iters: 15) {
            LegacySearch.search("0610", favourites: favourites, names: legacyNames, recent: recentNums).count
        }
        measureUs("legacy highlight(100 rows)", warmup: 5, iters: 25) {
            var hits = 0
            for p in names.people.prefix(100) where LegacySearch.nameRange("an", in: p.name) != nil { hits += 1 }
            return hits
        }

        // Add favourite's contacts: the screen's old filter, the helper made each time, and
        // the helper's list kept per index.
        measureUs("AddFavourite old inline filter (blank)", warmup: 3, iters: 15) {
            let results = names.people.flatMap { person in
                person.phones.map { ContactResult(kind: .contact, number: $0.number, name: person.name, label: $0.label, contactId: person.id) }
            }
            var seen = Set<String>()
            return results
                .filter { FavouritesRules.canStar($0.dialable) }
                .filter { r in ContactNumber.key(r.dialable).map { seen.insert("\(r.contactId ?? "")|\($0)").inserted } ?? false }
                .count
        }
        measureUs("AddFavouriteRules uncached (blank)", warmup: 3, iters: 15) {
            AddFavouriteRules.starrable(AddFavouriteRules.allNumbers(names)).count
        }
        measureUs("AddFavouriteRules.contacts (blank)", warmup: 3, iters: 25) {
            AddFavouriteRules.contacts("", names: names).count
        }
        measureUs("AddFavourite old inline filter ('an')", warmup: 3, iters: 15) {
            var seen = Set<String>()
            return ContactSearch.search("an", favourites: [], names: names, recent: [], perNumber: true)
                .filter { FavouritesRules.canStar($0.dialable) }
                .filter { r in ContactNumber.key(r.dialable).map { seen.insert("\(r.contactId ?? "")|\($0)").inserted } ?? false }
                .count
        }
        measureUs("AddFavouriteRules.contacts ('an')", warmup: 3, iters: 25) {
            AddFavouriteRules.contacts("an", names: names).count
        }

        // Number rules: bytes against characters.
        measureUs("NumberRules.normalizeOutbound(\(allRawNumbers.count)x)", warmup: 5, iters: 25) {
            var ok = 0
            for raw in allRawNumbers { if case .allowed = NumberRules.normalizeOutbound(raw) { ok += 1 } }
            return ok
        }
        measureUs("legacy normalizeOutbound(\(allRawNumbers.count)x)", warmup: 5, iters: 25) {
            var ok = 0
            for raw in allRawNumbers { if case .allowed = LegacyNumberRules.normalizeOutbound(raw) { ok += 1 } }
            return ok
        }
        measureUs("PhoneFormat.display(\(allRawNumbers.count)x)", warmup: 5, iters: 25) {
            var length = 0
            for raw in allRawNumbers { length += PhoneFormat.display(raw).utf8.count }
            return length
        }
        measureUs("legacy PhoneFormat.display(\(allRawNumbers.count)x)", warmup: 5, iters: 25) {
            var length = 0
            for raw in allRawNumbers { length += LegacyPhoneFormat.display(raw).utf8.count }
            return length
        }

        // Real LinkKit methods called by AddFavourite / Favourites
        let favModel = FavouritesModel(store: MemoryFavouritesStore(FavouritesResponse(numbers: favourites, version: 1)), log: { _ in })
        measureUs("FavouritesModel.contains(\(allRawNumbers.count)x)", warmup: 5, iters: 20) {
            var hits = 0
            for raw in allRawNumbers where favModel.contains(raw) { hits += 1 }
            return hits
        }
        measureUs("FavouritesRules.suggested(200h+1000s)", warmup: 5, iters: 25) {
            FavouritesRules.suggested(history: history, messages: sms, favourites: favourites, now: now).count
        }
        measureUs("FavouritesRules.tiles(24 favs)", warmup: 10, iters: 50) {
            FavouritesRules.tiles(favourites, names: names).count
        }

        let recCal = RecentsCalendar(timeZone: amsterdam, today: now)
        measureUs("RecentsRules.sections(200,fold)", warmup: 5, iters: 25) {
            RecentsRules.sections(history, selfDeviceId: selfDevice, seenUpTo: seenUpTo, calendar: recCal, missedOnly: false, names: names, fold: true).count
        }
        // Recents as the screen reads it: LinkModel keeps the sections while nothing they
        // come from changes (a keystroke elsewhere, a second ticking by).
        let rig = ModelRig(enrolled: true)
        rig.cache.save(HistoryResponse(entries: history))
        rig.model.reloadLocalState()
        rig.contacts.book = cards
        rig.contacts.build()
        measureUs("LinkModel.recentsSections (kept)", warmup: 5, iters: 25) {
            rig.model.recentsSections(selfDeviceId: selfDevice, seenUpTo: seenUpTo, calendar: recCal, missedOnly: false, query: "").count
        }
        measureUs("RecentsRules.unseenCount(200)", warmup: 10, iters: 50) {
            RecentsRules.unseenCount(history, seenUpTo: seenUpTo)
        }

        let legacyRecCal = LegacyRecentsCalendar(timeZone: amsterdam, today: now)
        measureUs("legacy RecentsRules.sections(200,fold)", warmup: 3, iters: 15) {
            LegacyRecentsRules.sections(history, selfDeviceId: selfDevice, seenUpTo: seenUpTo, calendar: legacyRecCal, missedOnly: false, names: names, fold: true).count
        }
        measureUs("RecentsRules.foldHistory(200)", warmup: 5, iters: 25) {
            RecentsRules.foldHistory(history, timeZone: amsterdam).count
        }
        measureUs("RecentsCalendar.init", warmup: 10, iters: 50) {
            RecentsCalendar(timeZone: amsterdam, today: now).dayLabel(now).utf8.count
        }
        measureUs("ZoneOffsets.init (a new zone and day)", warmup: 3, iters: 25) {
            ZoneOffsets(zone: amsterdam, day: 20_432).local(now).day
        }

        let smsCal = SMSCalendar(timeZone: amsterdam, today: now)
        let legacySMSCal = LegacySMSCalendar(timeZone: amsterdam, today: now)
        measureUs("legacy SMSRules.conversations(1000,40p)", warmup: 3, iters: 15) {
            LegacySMSRules.conversations(smsEntries, pending: [], readUpTo: readUpTo, baseline: baseline, calendar: legacySMSCal, names: names).count
        }
        let summary = SMSRules.summarize(smsEntries, pending: [], readUpTo: readUpTo, baseline: baseline)
        measureUs("SMSRules.rows (summary kept, 40p)", warmup: 5, iters: 25) {
            SMSRules.rows(summary, entries: smsEntries, pending: [], calendar: smsCal, names: names).count
        }
        measureUs("SMSCalendar.listTime(1000x)", warmup: 5, iters: 25) {
            var length = 0
            for e in smsEntries { length += smsCal.listTime(e.createdAt).utf8.count }
            return length
        }
        measureUs("legacy SMSCalendar.listTime(1000x)", warmup: 3, iters: 15) {
            let f = legacySMSCal.formatters()
            var length = 0
            for e in smsEntries { length += legacySMSCal.listTime(e.createdAt, f).utf8.count }
            return length
        }
        measureUs("SMSRules.conversations(1000,40p)", warmup: 5, iters: 25) {
            SMSRules.conversations(smsEntries, pending: [], readUpTo: readUpTo, baseline: baseline, calendar: smsCal, names: names).count
        }
        let targetPeer = sms[0].peer
        measureUs("SMSRules.thread(1000->1peer)", warmup: 5, iters: 30) {
            SMSRules.thread(peer: targetPeer, entries: smsEntries, pending: [], notes: [:], selfDeviceId: selfDevice, calendar: smsCal).count
        }
        measureUs("SMSRules.unreadCount(1000)", warmup: 10, iters: 50) {
            SMSRules.unreadCount(smsEntries, readUpTo: readUpTo, baseline: baseline)
        }

        // The inbox as the screens read it: SMSModel's cached list against working it out.
        let inbox = SMSModel(local: MemoryLocalState(), now: { self.now })
        for m in sms { inbox.apply(m) }
        measureUs("SMSModel.conversations (cached)", warmup: 5, iters: 25) {
            inbox.conversations(calendar: smsCal, names: names).count
        }
        measureUs("SMSModel.unreadCount (cached)", warmup: 10, iters: 50) { inbox.unreadCount }
        measureUs("SMSModel.thread (by peer)", warmup: 5, iters: 25) {
            inbox.thread(peer: targetPeer, calendar: smsCal).count
        }
        measureUs("SMSModel.apply(1000) one by one", warmup: 2, iters: 9) {
            let model = SMSModel(local: MemoryLocalState(), now: { self.now })
            for m in sms { model.apply(m) }
            return model.entries.count
        }

        // DeleteBook quadratic hides + pruneMessages (500 hidden msgs + 100 deleted peers)
        var delItems = DeletedItems()
        let delCount = fullRun ? 500 : 30
        delItems.hiddenMessages = (1...delCount).map { String(format: "90000000-0000-4000-8000-%012ld", $0) }
        delItems.hiddenConversations = (1...(fullRun ? 100 : 10)).map {
            DeletedConversation(peer: String(format: "+3169999%04d", $0), upTo: now.addingTimeInterval(-7200))
        }
        let book = DeleteBook(store: MemoryDeletedStore(delItems))
        measureUs("DeleteBook.hides(1000sms x \(delCount)del)", warmup: 5, iters: 25) {
            var hidden = 0
            for e in smsEntries where book.hides(e.message, createdAt: e.createdAt) { hidden += 1 }
            return hidden
        }
        measureUs("DeleteBook.pruneMessages(1000sms)", warmup: 5, iters: 25) {
            let b = DeleteBook(store: MemoryDeletedStore(delItems))
            b.pruneMessages(listed: smsEntries, before: b.items)
            return b.items.hiddenMessages.count + b.items.hiddenConversations.count
        }

        // PersonRules.info
        let person = names.people[0]
        measureUs("PersonRules.info(200h+1000s)", warmup: 5, iters: 25) {
            PersonRules.info(
                .contact(person.id), names: names, favourites: favourites, history: history, messages: sms,
                selfDeviceId: selfDevice, calendar: recCal
            )?.timeline.count ?? 0
        }

        // Separate plain (whole-second server format) and fractional Timestamp.parse!
        var plainSamples: [String] = []
        var fracSamples: [String] = []
        plainSamples.reserveCapacity(1000)
        fracSamples.reserveCapacity(1000)
        for i in 0..<1000 {
            plainSamples.append(iso(now.addingTimeInterval(-Double(i * 60))))
            fracSamples.append(String(format: "2026-12-10T20:%02d:%02d.%03dZ", (i / 60) % 60, i % 60, i % 1000))
        }
        measureUs("Timestamp.parse(1000 plain UTC)", warmup: 5, iters: 25) {
            var ok = 0
            for s in plainSamples where Timestamp.parse(s) != nil { ok += 1 }
            return ok
        }
        measureUs("Timestamp.parse(1000 fractional)", warmup: 5, iters: 25) {
            var ok = 0
            for s in fracSamples where Timestamp.parse(s) != nil { ok += 1 }
            return ok
        }

        // LinkJSON decode
        let pageData = try LinkJSON.encode(SMSMessagesResponse(status: "ready", messages: Array(sms.prefix(200))))
        measureUs("LinkJSON.decode(200 SMS)", warmup: 5, iters: 25) {
            (try? LinkJSON.decode(SMSMessagesResponse.self, from: pageData).messages.count) ?? 0
        }

        // CallerSeal.open (vector 1 from push_caller.json)
        if let cipher = CallerSeal.system {
            let vecKey = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
            let vecCall = "3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70"
            let vecSealed = "QEFCQ0RFRkdISUpLyYqfFRcOtDf48iAOm2QTW7G0CdN6mxI1xaqy-5_63qI"
            measureUs("CallerSeal.open(1000x)", warmup: 5, iters: 25) {
                var ok = 0
                for _ in 0..<1000 {
                    if case .number = CallerSeal.open(vecSealed, callId: vecCall, pushKey: vecKey, cipher: cipher) { ok += 1 }
                }
                return ok
            }
        }
    }
}
