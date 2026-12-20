import LinkKit
import SwiftUI
import UIKit
import XCTest
@testable import LinkUI

@MainActor
final class LinkUITests: XCTestCase {
    func testPreviewPlatformAnswers() async {
        let platform = PreviewPlatform(LinkPermissions(microphone: .denied, notifications: .undetermined, contacts: .limited), picked: "06 12 34 56 78")
        let microphone = await platform.requestMicrophone()
        XCTAssertEqual(microphone, .denied)
        let contacts = await platform.requestContacts()
        XCTAssertEqual(contacts, .limited)
        let picked = await platform.pickPhoneNumber()
        XCTAssertEqual(picked, "06 12 34 56 78")
        XCTAssertEqual(LinkPermissions(microphone: .granted, notifications: .granted).contacts, .undetermined)
    }

    /// A summary's Copy stays on this iPhone (no Universal Clipboard) and expires after a few
    /// minutes, as Android marks it sensitive.
    func testASummaryIsCopiedLocallyForAFewMinutes() throws {
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        let options = PrivateCopy.options(now: now)
        XCTAssertEqual(options[.localOnly] as? Bool, true)
        let expires = try XCTUnwrap(options[.expirationDate] as? Date)
        XCTAssertEqual(expires, now.addingTimeInterval(PrivateCopy.lifetime))
        XCTAssertTrue((60...600).contains(PrivateCopy.lifetime), "a few minutes")

        let pasteboard = try XCTUnwrap(UIPasteboard.withUniqueName())
        defer { UIPasteboard.remove(withName: pasteboard.name) }
        PrivateCopy.copy("Eva wil de afspraak verzetten.", to: pasteboard, now: Date())
        XCTAssertEqual(pasteboard.string, "Eva wil de afspraak verzetten.")
    }

    func testMessageLinksKeepTheWholeAddressAndLiteralText() {
        let payment = "https://www.example.com/payreq/m/abcDEF01-23456z?ref=a%20b&n=2#details"
        let second = "http://example.org/map"
        let body = "🛶 **Tickets** €12.50\n\(payment)\nSee (\(second))."
        let text = MessageText.linked(body)
        let links = text.runs.filter { $0.link != nil }
        XCTAssertEqual(String(text.characters), body)
        XCTAssertEqual(links.compactMap { $0.link?.absoluteString }, [payment, second])
        XCTAssertEqual(links.map { String(text[$0.range].characters) }, [payment, second])
    }

    func testMessagesOnlyOpenWebLinks() {
        let text = MessageText.linked("mailto:anna@example.com tel:12345 file:///tmp/sample custom://open")
        XCTAssertTrue(text.runs.allSatisfy { $0.link == nil })
        let www = MessageText.linked("Visit www.example.com for tickets.")
        XCTAssertEqual(www.runs.compactMap { $0.link?.host }, ["www.example.com"])
    }

    // MARK: Fold

    func testPanesStayClearOfTheHinge() {
        // The unfolded inner screen: 951 pt wide, the hinge at x = 455–495.
        let pane = Fold.paneWidth(951)
        XCTAssertLessThanOrEqual(pane, 455, "left pane reaches the hinge")
        XCTAssertGreaterThanOrEqual(951 - pane, 495, "right pane starts on the hinge")
        XCTAssertGreaterThanOrEqual(pane, 440, "panes waste room")
    }

    func testTwoPanesOnlyForARegularWidthInLandscape() {
        XCTAssertTrue(Fold.isSplit(size: CGSize(width: 951, height: 669), horizontalSizeClass: .regular))
        XCTAssertFalse(Fold.isSplit(size: CGSize(width: 466, height: 678), horizontalSizeClass: .compact))
        XCTAssertFalse(Fold.isSplit(size: CGSize(width: 951, height: 669), horizontalSizeClass: .compact))
        XCTAssertFalse(Fold.isSplit(size: CGSize(width: 669, height: 951), horizontalSizeClass: .regular))
        XCTAssertFalse(Fold.isSplit(size: CGSize(width: 678, height: 466), horizontalSizeClass: .regular))
    }

    // MARK: Keypad

    func testKeypadSaysWhatKindOfNumberItCalls() {
        XCTAssertEqual(KeypadText.kindLine("0201234567"), "Landline · calls out on your mobile number")
        XCTAssertEqual(KeypadText.kindLine("0612345678"), "Mobile · calls out on your mobile number")
        XCTAssertEqual(KeypadText.kindLine("0851234567"), "Calls out on your mobile number")
        XCTAssertEqual(KeypadText.kindLine("08001234"), "Calls out on your mobile number")
        XCTAssertNil(KeypadText.kindLine(""))
        XCTAssertEqual(KeypadText.kindLine("1233"), "Voicemail · calls out on your mobile number")
        XCTAssertEqual(KeypadText.kindLine("0612345678", contact: ContactMatch(name: "Sanne Visser", label: "Work")), "Sanne Visser · Work")
        XCTAssertEqual(KeypadText.kindLine("0612345678", contact: ContactMatch(name: "Sanne Visser")), "Sanne Visser · Mobile")
        // A number Link can't call says nothing, contact or not.
        XCTAssertNil(KeypadText.kindLine("0900 1234567", contact: ContactMatch(name: "Premium")))
    }

    /// Long press on 0 types "+"; on the keypad's 1 it calls voicemail; not on the tone pad.
    func testLongPresses() {
        XCTAssertEqual(DialPad.longPress("0", voicemail: true), .type("+"))
        XCTAssertEqual(DialPad.longPress("0", voicemail: false), .type("+"))
        XCTAssertEqual(DialPad.longPress("1", voicemail: true), .voicemail)
        XCTAssertNil(DialPad.longPress("1", voicemail: false))
        XCTAssertNil(DialPad.longPress("5", voicemail: true))
        XCTAssertNil(DialPad.longPress("#", voicemail: true))
        // The tone pad sends DTMF, which has no "+".
        XCTAssertNil(DialPad.longPress("0", voicemail: false, plus: false))
        XCTAssertEqual(DialPad.longPress("1", voicemail: true, plus: false), .voicemail)
    }

    /// Holding 1 calls voicemail on an empty keypad and types a 1 while a number is being
    /// typed; the voicemail mark on 1 stays either way (the long press is always there).
    func testHoldingOneCallsVoicemailOnlyOnAnEmptyKeypad() {
        var voicemail = 0
        var keys: [Character] = []
        func screen(_ input: String) -> KeypadScreen {
            KeypadScreen(state: KeypadState(input: input), onKey: { keys.append($0) }, onVoicemail: { voicemail += 1 })
        }
        screen("").holdOne()
        XCTAssertEqual(voicemail, 1)
        XCTAssertEqual(keys, [])
        screen("06").holdOne()
        XCTAssertEqual(voicemail, 1)
        XCTAssertEqual(keys, ["1"])
    }

    /// The tap that ends a long press isn't a key press; when the call screen covered the
    /// keypad before the finger lifted (holding 1 for voicemail), that tap never comes, and
    /// the next press on 1 must still type.
    func testALongPressSwallowsOnlyItsOwnTap() {
        var latch = LongPressLatch()
        latch.pressBegan()
        XCTAssertTrue(latch.tapped(), "a plain tap types")

        latch.pressBegan()
        latch.longPressed()
        XCTAssertFalse(latch.tapped(), "the release after a long press doesn't")
        latch.pressBegan()
        XCTAssertTrue(latch.tapped())

        // Voicemail: the call screen came up, the release never reached the key.
        latch.pressBegan()
        latch.longPressed()
        latch.pressBegan()
        XCTAssertTrue(latch.tapped(), "the next press on 1 types a 1")
    }

    /// A picked contact's number goes on the keypad as national digits.
    func testAPickedNumberGoesOnTheKeypad() {
        XCTAssertEqual(KeypadText.input(ContactNumber.dialable("+31 (0)6 12 34 56 78")), "0612345678")
        XCTAssertEqual(KeypadText.input(ContactNumber.dialable("tel:+31-20-123-4567;ext=9")), "0201234567")
        XCTAssertEqual(KeypadText.input(ContactNumber.dialable("+49 30 123456")), "+4930123456")
    }

    func testRecentsAndPastedNumbersBecomeNationalDigits() {
        XCTAssertEqual(KeypadText.input("+31 20 123 4567"), "0201234567")
        XCTAssertEqual(KeypadText.input("06-1234 5678"), "0612345678")
        XCTAssertEqual(KeypadText.input("call me: 0031 30 1234567"), "0301234567")
        XCTAssertEqual(KeypadText.input(String(repeating: "1", count: 40)).count, KeypadText.maxInput)
    }

    /// Suggestions take room from the keys, never below their smallest height: on the
    /// outer screen two fit, unfolded three.
    func testSuggestionsFitAboveTheKeys() {
        XCTAssertEqual(KeypadText.suggestionsShown(3, height: 595, reserved: 258), 2)
        XCTAssertEqual(KeypadText.suggestionsShown(3, height: 669, reserved: 258), 3)
        XCTAssertEqual(KeypadText.suggestionsShown(1, height: 669, reserved: 258), 1)
        XCTAssertEqual(KeypadText.suggestionsShown(3, height: 480, reserved: 258), 0)
        XCTAssertEqual(KeypadText.suggestionsShown(0, height: 900, reserved: 258), 0)
    }

    /// The keys follow the height: the chip, number, keys and call row fit a short window,
    /// and a phone on its side gets the number beside the keys.
    func testTheKeypadFitsShortWindows() {
        let reserved: CGFloat = 258 + 44 // a whole number with its chips
        for size in [CGSize(width: 375, height: 480), CGSize(width: 375, height: 560), CGSize(width: 466, height: 600)] {
            let layout = KeypadLayout.make(size: size, compactHeight: false, reserved: reserved, suggestions: 3)
            XCTAssertFalse(layout.sideBySide, "\(size)")
            XCTAssertLessThanOrEqual(layout.height(reserved: reserved), size.height, "\(size) overflows")
        }
        let tall = KeypadLayout.make(size: CGSize(width: 466, height: 640), compactHeight: false, reserved: 258, suggestions: 0)
        XCTAssertEqual(tall.keyHeight, KeypadLayout.maxKeyHeight, "room to spare: full-size keys")
        for height: CGFloat in [300, 320, 375] {
            let side = KeypadLayout.make(size: CGSize(width: 667, height: height), compactHeight: true, reserved: reserved, suggestions: 3)
            XCTAssertTrue(side.sideBySide)
            XCTAssertLessThanOrEqual(side.height(reserved: reserved), height, "on its side at \(height)")
            XCTAssertGreaterThanOrEqual(side.keyHeight, 44)
        }
        // Unfolded the keypad is a tall pane, however iOS names the height: one column.
        let pane = KeypadLayout.make(size: CGSize(width: 455, height: 620), compactHeight: true, reserved: 258, suggestions: 3)
        XCTAssertFalse(pane.sideBySide)
    }

    func testAWholeNumberGetsItsChips() {
        XCTAssertTrue(KeypadState(input: "0612345678").complete)
        XCTAssertTrue(KeypadState(input: "1233").complete)
        XCTAssertFalse(KeypadState(input: "0612").complete)
        XCTAssertFalse(KeypadState(input: "112").complete)
        XCTAssertEqual(Samples.keypadSuggesting.suggestions.map(\.title), ["Bram Jansen", "Sanne Visser"], "favourites first")
    }

    // MARK: Home

    func testLinkOpensOnContacts() {
        let nav = HomeNavigation()
        XCTAssertEqual(nav.tab, .contacts)
        XCTAssertEqual(nav.list, .contacts)
        XCTAssertNil(nav.top(split: false))
        XCTAssertNil(nav.top(split: true), "unfolded: the keypad on the right")
        XCTAssertEqual(HomeTab.allCases, [.contacts, .recents, .keypad, .messages])
    }

    func testScreensOpenOnTheTabOrOnTheRight() {
        var nav = HomeNavigation()
        nav.show(.person(Samples.sanne), split: false)
        XCTAssertEqual(nav.contacts, [.person(Samples.sanne)])
        nav.push(.conversation(Samples.smsPeer), split: false)
        XCTAssertEqual(nav.contacts, [.person(Samples.sanne), .conversation(Samples.smsPeer)])
        XCTAssertEqual(nav.visiblePeer(split: false), Samples.smsPeer)
        XCTAssertTrue(nav.messagesVisible(split: false), "a conversation on Contacts' stack is read")
        nav.push(.conversation(Samples.smsPeer), split: false)
        XCTAssertEqual(nav.contacts.count, 2, "the same screen isn't pushed twice")

        // From the keypad a page opens on Contacts; a conversation on Messages.
        nav = HomeNavigation(tab: .keypad)
        nav.push(.settings, split: false)
        XCTAssertEqual(nav.tab, .contacts)
        XCTAssertEqual(nav.contacts, [.settings])
        nav = HomeNavigation(tab: .keypad)
        nav.openConversation("+31612345678", split: false)
        XCTAssertEqual(nav.tab, .messages)
        XCTAssertEqual(nav.messages, [.conversation("+31612345678")])

        // Unfolded everything opens on the right; Keypad brings the keypad back.
        nav = HomeNavigation()
        nav.show(.person(Samples.sanne), split: true)
        nav.push(.history(Samples.sanne), split: true)
        XCTAssertEqual(nav.detail, [.person(Samples.sanne), .history(Samples.sanne)])
        nav.show(.conversation("+31612345678"), split: true)
        XCTAssertEqual(nav.detail, [.conversation("+31612345678")])
        XCTAssertEqual(nav.visiblePeer(split: true), "+31612345678")
        nav.showKeypad(split: true)
        XCTAssertEqual(nav.detail, [])

        // New message gives way to the conversation it sent.
        nav = HomeNavigation(tab: .messages, messages: [.newMessage])
        nav.replaceTop(with: .conversation("+31612345678"), split: false)
        XCTAssertEqual(nav.messages, [.conversation("+31612345678")])
    }

    /// Unfolding shows the tab's list on the left and its stack on the right; folding goes
    /// back to the list's tab with what was on the right.
    func testFoldingKeepsWhatsOpen() {
        var nav = HomeNavigation(tab: .messages, messages: [.conversation("+31612345678")])
        nav.fold(split: true)
        XCTAssertEqual(nav.list, .messages)
        XCTAssertEqual(nav.detail, [.conversation("+31612345678")])
        XCTAssertEqual(nav.visiblePeer(split: true), "+31612345678")
        nav.pick(.contacts)
        nav.show(.person(Samples.sanne), split: true)
        nav.fold(split: false)
        XCTAssertEqual(nav.tab, .contacts)
        XCTAssertEqual(nav.contacts, [.person(Samples.sanne)])
        XCTAssertEqual(nav.messages, [], "the conversation moved to the right, and was closed there")

        // Closed on the right (Keypad): folding doesn't bring it back.
        nav.fold(split: true)
        XCTAssertEqual(nav.detail, [.person(Samples.sanne)])
        nav.showKeypad(split: true)
        nav.fold(split: false)
        XCTAssertEqual(nav.tab, .contacts)
        XCTAssertEqual(nav.contacts, [])

        // The keypad tab unfolds to the keypad on the right, and folds back to it.
        nav = HomeNavigation(tab: .keypad, list: .recents)
        nav.fold(split: true)
        XCTAssertEqual(nav.list, .recents)
        XCTAssertEqual(nav.detail, [])
        nav.fold(split: false)
        XCTAssertEqual(nav.tab, .keypad)

        // Recents counts as seen only while its list is on screen.
        nav = HomeNavigation(tab: .recents)
        XCTAssertTrue(nav.recentsVisible(split: false))
        XCTAssertFalse(nav.recentsVisible(split: true), "unfolded the left pane shows Contacts")
        nav.pick(.recents)
        XCTAssertTrue(nav.recentsVisible(split: true))

        nav.reset()
        XCTAssertEqual(nav, HomeNavigation())
    }

    // MARK: Contacts

    func testContactsListAndItsSections() {
        let state = Samples.contactsState()
        XCTAssertEqual(state.favourites.map(\.label), ["Anna", "Mam", "Bram", "Sanne", "Huisarts De Linde"])
        XCTAssertEqual(state.sections.map(\.letter), ["A", "B", "D", "E", "H", "M", "S", "T", "Z"])
        XCTAssertEqual(state.sections.first?.people.map(\.name), ["Anna de Vries", "Anouk Meijer", "Arjen Bos"])
        // The index's own sections (as the app passes them) list the same.
        let indexed = ContactsUiState(people: Samples.contacts.people, index: Samples.contacts.sections)
        func flat(_ s: ContactsUiState) -> [[String]] { s.sections.map { [$0.letter] + $0.people.map(\.id) } }
        XCTAssertEqual(flat(indexed), flat(state))
        XCTAssertEqual(flat(indexed).flatMap { $0.dropFirst() }, Samples.contacts.people.map(\.id))
        XCTAssertEqual(flat(ContactsUiState(people: Samples.contacts.people, index: [])), flat(state), "an index for other people isn't used")
        // Without Contacts: favourites as numbers, nobody listed.
        let ask = Samples.contactsState(access: .ask)
        XCTAssertEqual(ask.favourites.first?.label, "06 2345 6789")
        XCTAssertTrue(ask.people.isEmpty)
        XCTAssertEqual(Samples.contactsState(query: "an").results.map(\.title), ["Anna de Vries", "Anouk Meijer", "Bakkerij Anker"])
    }

    func testThePersonPages() {
        let sanne = Samples.person(Samples.sanne)
        XCTAssertEqual(sanne.info.title, "Sanne Visser")
        XCTAssertEqual(sanne.info.numbers.map(\.label), ["Mobile", "Work"])
        XCTAssertEqual(sanne.info.numbers.map(\.favourite), [true, false])
        XCTAssertNil(sanne.subtitle)
        XCTAssertEqual(sanne.info.timeline.first?.title, "“Running ten minutes late, sorry!”")
        let stranger = Samples.person(Samples.stranger)
        XCTAssertNil(stranger.info.name)
        XCTAssertEqual(stranger.info.title, "06 5123 4567")
        XCTAssertEqual(stranger.subtitle, "Mobile")
        XCTAssertEqual(stranger.info.timeline.count, 2)
        let tom = Samples.person(Samples.tom)
        XCTAssertEqual(tom.refusal, .international)
        XCTAssertTrue(tom.info.timeline.isEmpty)
    }

    func testAddFavouriteOffersCallableNumbers() {
        let state = Samples.addFavourite
        XCTAssertFalse(state.contacts.contains { $0.name == "Tom Becker" }, "a German number can't be a favourite")
        XCTAssertTrue(state.contacts.contains { $0.name == "Sanne Visser" && $0.favourite })
        XCTAssertFalse(state.suggested.contains { Samples.favourites.contains($0.number) })
        XCTAssertLessThanOrEqual(state.suggested.count, 5)
        XCTAssertEqual(Samples.editFavourites().tiles.last?.name, nil, "a favourite this phone has no contact for")
    }

    func testAvatarTintsAreLinksOwn() {
        XCTAssertEqual(LinkColor.avatars.count, Avatar.tints)
    }

    // MARK: Calls

    func testCallerTitles() {
        var call = CallUi(callId: "c", direction: .inbound, phase: .ringing)
        XCTAssertEqual(CallText.title(call), "Link")
        call.numberLoaded = true
        XCTAssertEqual(CallText.title(call), "Unknown number")
        call.withheld = true
        XCTAssertEqual(CallText.title(call), "Withheld number")
        call.number = "+31612345678"
        XCTAssertEqual(CallText.title(call), "06 1234 5678")
        call.contact = ContactMatch(name: "Sanne Visser", label: "Mobile")
        XCTAssertEqual(CallText.title(call), "Sanne Visser")
        XCTAssertEqual(call.numberLine, "06 1234 5678 · Mobile")
        let voicemail = CallUi(callId: "v", direction: .outbound, phase: .calling, number: NumberRules.voicemail, numberLoaded: true)
        XCTAssertEqual(CallText.title(voicemail), "Voicemail")
        XCTAssertEqual(Samples.ringingContact.callerTitle, "Sanne Visser")
    }

    func testCallStatusLines() {
        let now = Samples.now
        var call = CallUi(callId: "c", direction: .outbound, phase: .calling)
        XCTAssertEqual(CallText.status(call, now: now), "Calling…")
        call.phase = .answering
        XCTAssertEqual(CallText.status(call, now: now), "Connecting…")
        call.phase = .connected
        XCTAssertEqual(CallText.status(call, now: now), "Connected")
        call.connectedAt = now.addingTimeInterval(-192)
        XCTAssertEqual(CallText.status(call, now: now), "03:12")
        // Connected, Link still waiting for the Pixel's audio: as before it connected.
        call.audioPending = true
        XCTAssertEqual(CallText.status(call, now: now), "Connecting…")
        call.pickup = true
        XCTAssertEqual(CallText.status(call, now: now), "Picking up…")
        call.pickup = false
        call.audioPending = false
        XCTAssertEqual(CallText.status(call, now: now), "03:12")
        XCTAssertEqual(CallText.status(Samples.connectedAudioPending, now: now), "Connecting…")
        call.audioPending = true
        call.phase = .ended
        call.end = CallEnd("Missed call", "the caller hung up", missed: true)
        XCTAssertEqual(CallText.status(call, now: now), "Missed call · the caller hung up")
    }

    func testIncomingScreenForRingingAndUnansweredEndings() {
        var call = CallUi(callId: "c", direction: .inbound, phase: .ringing)
        XCTAssertTrue(CallText.showsIncomingScreen(call))
        call.phase = .ended
        XCTAssertTrue(CallText.showsIncomingScreen(call), "answered elsewhere or missed")
        call.connectedAt = Samples.now
        XCTAssertFalse(CallText.showsIncomingScreen(call), "a call that was talked ends on the in-call screen")
        XCTAssertFalse(CallText.showsIncomingScreen(CallUi(callId: "o", direction: .outbound, phase: .ended)))
    }

    func testAudioRouteLabels() {
        XCTAssertEqual(CallText.routeLabel(AudioRoute(id: "e", type: .earpiece, name: "iPhone")), "Phone")
        XCTAssertEqual(CallText.routeLabel(AudioRoute(id: "s", type: .speaker, name: "Speaker")), "Speaker")
        XCTAssertEqual(CallText.routeLabel(AudioRoute(id: "w", type: .wired, name: "Headphones")), "Wired headset")
        XCTAssertEqual(CallText.routeLabel(AudioRoute(id: "b", type: .bluetooth, name: "AirPods Pro")), "AirPods Pro")
    }

    // MARK: Settings

    func testSipCheckLine() {
        let zone = Samples.timeZone
        let now = Samples.now
        XCTAssertEqual(SettingsText.sipLine(checkedAt: nil, ok: nil, now: now, timeZone: zone), "SIP account not checked yet")
        XCTAssertEqual(SettingsText.sipLine(checkedAt: now, ok: false, now: now, timeZone: zone), "SIP account check failed")
        let today = Timestamp.parse("2026-12-10T20:02:00Z")
        XCTAssertEqual(SettingsText.sipLine(checkedAt: today, ok: true, now: now, timeZone: zone), "SIP account checked at 21:02")
        let earlier = Timestamp.parse("2026-12-08T07:45:00Z")
        XCTAssertEqual(SettingsText.sipLine(checkedAt: earlier, ok: nil, now: now, timeZone: zone), "SIP account checked on 8 Dec at 08:45")
    }

    func testSettingsLines() {
        XCTAssertEqual(SettingsText.enrolledOn("2026-12-10T20:00:00Z", timeZone: Samples.timeZone), "10 Dec 2026")
        XCTAssertEqual(SettingsText.enrolledOn(nil), "")
        XCTAssertEqual(SettingsText.serverLine(host: "10.42.0.40", reachable: true), "10.42.0.40 · reachable")
        XCTAssertEqual(SettingsText.serverLine(host: "10.42.0.40", reachable: false), "Can't reach 10.42.0.40")
        XCTAssertEqual(SettingsText.serverLine(host: "10.42.0.40", reachable: false, pinMismatch: true), "10.42.0.40 · key changed")
        XCTAssertEqual(SettingsText.serverLine(host: "10.42.0.40", reachable: nil), "10.42.0.40 · checking…")
        XCTAssertEqual(SettingsText.pushLine(false), "Push not set up")
        XCTAssertEqual(SettingsText.alertsLine(true), "Notifications ready")
        XCTAssertEqual(SettingsText.alertsLine(false), "Off: allow notifications for Link")
        XCTAssertEqual(SettingsText.alertsLine(nil), "Checking…")
        XCTAssertEqual(SettingsText.contactsLine(.granted), "Names from your contacts")
        XCTAssertEqual(SettingsText.contactsLine(.limited), "Names from the contacts you picked")
        XCTAssertEqual(SettingsText.contactsLine(.denied), "Off: Link shows numbers")
        XCTAssertEqual(SettingsText.contactsLine(.undetermined), "Show names instead of numbers")
        XCTAssertEqual(WelcomeScreen.shellDoubleQuote(#"Alex's "$iPhone`\"#), #"Alex's \"\$iPhone\`\\"#)
    }

    /// Settings' Server address row says which kind of address the server is used at.
    func testServerAddressRow() {
        XCTAssertEqual(Samples.settings.serverKind, "Home network", "the default: an enrolled phone's LAN address")
        XCTAssertEqual(ServerAddress.kind(of: "https://100.101.102.103:8443/").label, "Tailscale")
        XCTAssertEqual(Samples.addressConfirm.kind?.label, "Tailscale")
        XCTAssertEqual(
            AddressText.confirm(pinPrefix: "q3Vx Tz8L Ka2M", display: "100.101.102.103", kindLabel: "Tailscale"),
            "It's your Link server: its key matches (q3Vx Tz8L Ka2M). Switch to 100.101.102.103 (Tailscale)? Calls, texts and updates then use this address."
        )
    }

    func testEnrolledCardDetail() {
        var state = PermissionsUiState(permissions: LinkPermissions(microphone: .granted, notifications: .granted), enrolledAs: "iPhone Duo")
        XCTAssertEqual(state.enrolledDetail, "Checking push… · Checking SIP account…")
        state.pushReady = true
        state.sipChecked = false
        XCTAssertEqual(state.enrolledDetail, "Push ready · SIP account check failed")
    }

    // MARK: Messages

    func testNewMessageSendsOnlyWhatCanBeSent() {
        var state = NewMessageUiState(to: "", draft: "Hi")
        XCTAssertFalse(state.canSend, "no recipient yet")
        state.to = "06 1234 5678"
        XCTAssertNil(state.toLine)
        XCTAssertTrue(state.canSend)
        state.to = "0900"
        XCTAssertEqual(state.toLine, "Premium-rate numbers can't be texted from Link.")
        XCTAssertFalse(state.canSend)
        state.to = "112"
        XCTAssertEqual(state.toLine, "Emergency numbers can't be texted from Link.")
        state.to = "0612"
        state.toError = "That isn't a phone number."
        XCTAssertEqual(state.toLine, "That isn't a phone number.", "the last Send's refusal until the number changes")
        state = NewMessageUiState(to: "0612345678", draft: "Hi 😀")
        XCTAssertFalse(state.canSend)
        XCTAssertEqual(state.check.error, "Emoji and some symbols can't be sent by SMS.")
        state = NewMessageUiState(to: "0612345678", draft: "Hi", composerOn: false)
        XCTAssertFalse(state.canSend)
    }

    func testConversationHeaderAndComposer() {
        let number = Samples.conversation()
        XCTAssertEqual(number.title, "06 1234 5678")
        XCTAssertEqual(number.subtitle, "Mobile")
        XCTAssertTrue(number.callable)
        XCTAssertNil(number.replyBlock)
        XCTAssertTrue(number.canSend)
        XCTAssertEqual(number.check.counter, "22/70")
        let odido = Samples.conversation(peer: "Odido")
        XCTAssertEqual(odido.title, "Odido")
        XCTAssertNil(odido.subtitle)
        XCTAssertFalse(odido.callable)
        XCTAssertEqual(odido.replyBlock, "You can't reply to Odido.")
        XCTAssertFalse(odido.canSend)
        XCTAssertFalse(Samples.conversation(draft: "").canSend, "an empty body")
        let contact = Samples.conversation(names: Samples.contacts)
        XCTAssertEqual(contact.title, "Sanne Visser")
        XCTAssertEqual(contact.subtitle, "06 1234 5678 · Mobile")
        XCTAssertEqual(Samples.conversation(peer: "Odido", names: Samples.contacts).title, "Odido")
    }

    func testNewMessageNamesTheContact() {
        XCTAssertEqual(NewMessageUiState(to: "0612345678").toDetail, "Mobile")
        XCTAssertEqual(NewMessageUiState(to: "0612345678", toContact: ContactMatch(name: "Sanne Visser", label: "Mobile")).toDetail, "Sanne Visser · Mobile")
        XCTAssertNil(NewMessageUiState(to: "Odido").toDetail)
    }

    func testSampleNamesAreMadeUp() {
        let rows = Samples.messages(names: Samples.contacts).rows
        XCTAssertEqual(rows.first?.title, "Sanne Visser")
        XCTAssertEqual(rows.first?.isContact, true)
        let recents = Samples.recents(names: Samples.contacts).sections.flatMap(\.rows)
        XCTAssertEqual(recents.first { $0.callId == "a2" }?.title, "Sanne Visser")
        XCTAssertEqual(recents.first { $0.callId == "a2" }?.numberLine, "06 1234 5678 · Mobile")
        XCTAssertEqual(recents.first { $0.callId == "a8" }?.title, "Voicemail")
    }

    func testSampleInboxShowsEveryKindOfRow() {
        let rows = Samples.messages().rows
        XCTAssertEqual(rows.first?.title, "06 1234 5678")
        XCTAssertEqual(rows.first?.trouble, .notSent)
        XCTAssertEqual(rows.map(\.unread).reduce(0, +), Samples.smsUnread)
        XCTAssertEqual(Samples.smsUnread, 2)
        XCTAssertEqual(rows.last?.time, "24 Dec 2025")
    }

    /// The Status samples are the contract's fixtures, so the screenshots show what Link sends.
    func testStatusSamplesAreTheContractsFixtures() throws {
        var dir = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
        while !FileManager.default.fileExists(atPath: dir.appendingPathComponent("server/callsvc/api/fixtures").path) {
            XCTAssertNotEqual(dir.path, "/", "no server/callsvc/api/fixtures above \(#filePath)")
            if dir.path == "/" { return }
            dir.deleteLastPathComponent()
        }
        let samples = [
            "status_response.json": Samples.status, "status_response_no_service.json": Samples.statusNoService,
            "status_response_no_gateway.json": Samples.statusNoGateway,
        ]
        for (name, sample) in samples {
            let data = try Data(contentsOf: dir.appendingPathComponent("server/callsvc/api/fixtures/\(name)"))
            XCTAssertEqual(try LinkJSON.decode(StatusResponse.self, from: data), sample, name)
        }
        XCTAssertEqual(Samples.bars()?.description, "Pixel signal: 3 of 4 bars, 4G")
        XCTAssertEqual(Samples.bars(Samples.statusNoService)?.description, "Pixel: no mobile service")
        XCTAssertNil(Samples.bars(Samples.statusNoGateway), "no bars without a paired Pixel")
    }

    /// The bars open Status on the tab's stack, or on the right; Settings › Status goes over
    /// Settings.
    func testStatusOpensFromTheBarsAndSettings() {
        var nav = HomeNavigation(tab: .recents)
        nav.push(.status, split: false)
        XCTAssertEqual(nav.recents, [.status])
        XCTAssertEqual(nav.top(split: false), .status)
        nav = HomeNavigation(contacts: [.settings])
        nav.push(.status, split: false)
        XCTAssertEqual(nav.contacts, [.settings, .status])
        nav = HomeNavigation(detail: [.settings])
        nav.push(.status, split: true)
        XCTAssertEqual(nav.detail, [.settings, .status])
        XCTAssertEqual(nav.top(split: true), .status)
    }

    /// The quiet hours sample is the contract's fixture; the screen's words come from it.
    func testQuietHoursSamplesAndWords() throws {
        var dir = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
        while !FileManager.default.fileExists(atPath: dir.appendingPathComponent("server/callsvc/api/fixtures").path) {
            XCTAssertNotEqual(dir.path, "/", "no server/callsvc/api/fixtures above \(#filePath)")
            if dir.path == "/" { return }
            dir.deleteLastPathComponent()
        }
        let data = try Data(contentsOf: dir.appendingPathComponent("server/callsvc/api/fixtures/settings_response.json"))
        XCTAssertEqual(try LinkJSON.decode(SettingsResponse.self, from: data), Samples.quietHoursSettings)
        XCTAssertEqual(Samples.settings.quietHours, "22:30–07:00")

        let scheduled = Samples.quietHours()
        XCTAssertEqual(scheduled.mode, .scheduled)
        XCTAssertEqual(scheduled.status, "On until 07:00")
        XCTAssertTrue(scheduled.active)
        XCTAssertEqual(Samples.quietHours(active: false).status, "Starts at 22:30")
        XCTAssertFalse(Samples.quietHours(active: false).active)
        XCTAssertEqual(Samples.quietHours(.on).status, "On now")
        XCTAssertNil(Samples.quietHours(.off).status)
        XCTAssertFalse(Samples.quietHours(.off).active)
        // The change on its way shows at once; Link's word stays until it answers.
        let saving = Samples.quietHours(.off, saving: .mode(.on))
        XCTAssertEqual(saving.mode, .on)
        XCTAssertNil(saving.status)
        XCTAssertTrue(saving.saving)
        XCTAssertEqual(QuietHoursUiState(shown: nil).mode, .off)

        // The wheel holds a time of day without a zone.
        for time in ["00:00", "07:00", "22:30", "23:59"] { XCTAssertEqual(TimeOfDay.text(TimeOfDay.date(time)), time) }
        XCTAssertEqual(
            QuietHoursText.footnote,
            "Only Favourites can ring through if you allow it. Other calls go to the assistant or voicemail. Texts still arrive. "
                + "Messages the assistant takes wait in Recents without a notification."
        )

        // Recents: the call quiet hours sent to voicemail.
        let row = try XCTUnwrap(Samples.recents(names: Samples.contacts, quietHours: true).sections.first?.rows.first)
        XCTAssertEqual(row.title, "Eva Mulder")
        XCTAssertEqual(row.subtitle, "Missed · 21:25 · quiet hours")
        XCTAssertEqual(row.summary, "Missed · quiet hours · Mobile")
    }

    /// The phones and code samples are the contract's fixtures; the rows' words come from them.
    func testPhonesSamplesAndWords() throws {
        var dir = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
        while !FileManager.default.fileExists(atPath: dir.appendingPathComponent("server/callsvc/api/fixtures").path) {
            XCTAssertNotEqual(dir.path, "/", "no server/callsvc/api/fixtures above \(#filePath)")
            if dir.path == "/" { return }
            dir.deleteLastPathComponent()
        }
        let fixtures = dir.appendingPathComponent("server/callsvc/api/fixtures")
        XCTAssertEqual(try LinkJSON.decode(DevicesResponse.self, from: try Data(contentsOf: fixtures.appendingPathComponent("devices_response.json"))), Samples.devices)
        XCTAssertEqual(
            try LinkJSON.decode(EnrollmentCodeResponse.self, from: try Data(contentsOf: fixtures.appendingPathComponent("enrollment_code_response.json"))),
            Samples.enrollmentCode
        )
        let rows = try XCTUnwrap(Samples.phones().phones)
        XCTAssertEqual(rows.map(\.name), ["iPhone Duo", "Galaxy Z Fold8", "Old Pixel"])
        XCTAssertEqual(rows.map(\.line), ["iPhone · 0.1.0 (1) · Seen 04:58", "Android · 0.13.0 (13) · This phone", "Android · 0.9.0 (9) · Disabled"])
        XCTAssertEqual(rows.map(\.symbol), ["iphone", "smartphone", "smartphone"])
        XCTAssertNil(Samples.phones(unlocked: false).phones, "nothing listed while shut")
        let code = try XCTUnwrap(Samples.phones(code: true).code)
        XCTAssertEqual(code.code, "H3RW-8KXQ-PM4T")
        XCTAssertEqual(code.server, "10.42.0.66")
        XCTAssertEqual(code.expiry(at: Samples.phonesNow), "Works once, until 05:43 · 10 min left")
        XCTAssertFalse(code.ranOut(at: Samples.phonesNow))
        XCTAssertEqual(code.expiry(at: code.expiresAt), PhonesRules.codeRanOut, "it says when it has run out")
        XCTAssertTrue(code.ranOut(at: code.expiresAt))
        XCTAssertNotNil(QRCodeImage.image(code.link), "the QR code draws")
        XCTAssertTrue(PhonesText.scanHint.hasSuffix("The new phone must be on the home Wi-Fi (without Tailscale)."))
        // Settings' Pixel battery and Phones rows.
        XCTAssertEqual(Samples.settings.batteryCare?.care, BatteryCare(enabled: true, limitPercent: 85))
        XCTAssertEqual(Samples.settings.phones, PhonesRowState())
        XCTAssertEqual(BatteryCareText.title, "Pixel battery")
        XCTAssertEqual(BatteryCareText.limit, "Limit charging")
    }

    /// Joining at home: the key row, the PIN row's words and button, and Add a phone hidden
    /// once a PIN is set (an open Add a phone closes then).
    func testPhonesPinAndServerKey() throws {
        let notSet = Samples.phones()
        XCTAssertEqual(notSet.serverKey, Samples.sampleKey)
        XCTAssertTrue(notSet.codesOffered)
        XCTAssertTrue(notSet.pinRowShown)
        let set = Samples.phones(pin: .set)
        XCTAssertFalse(set.codesOffered, "codes hidden once a PIN is set")
        XCTAssertTrue(Samples.phones(pin: .older).codesOffered, "an older Link keeps its codes")
        XCTAssertFalse(Samples.phones(pin: .older).pinRowShown)
        XCTAssertFalse(Samples.phones(pin: .unknown).pinRowShown, "nothing said before Link answered")
        XCTAssertTrue(Samples.phones(pin: .homeOnly).codesOffered)

        var sheets = PhonesSheets(adding: true)
        sheets.follow(notSet)
        XCTAssertTrue(sheets.adding)
        sheets.follow(set)
        XCTAssertFalse(sheets.adding, "Add a phone closes once a PIN is set")

        XCTAssertEqual(HomeServer.fingerprint(Samples.sampleKey), "q3Vx Tz8L Ka2M")
        XCTAssertEqual(PairingText.pinSubtitle(.set), "Set · new phones enter it on home Wi-Fi")
    }

    /// Connect at home shows the offered server key, including for a locked installation.
    func testConnectAtHomePages() {
        let found = Samples.pair(.found)
        XCTAssertEqual(found.key, Samples.sampleKey)
        XCTAssertEqual(found.host, "192.168.30.5")
        XCTAssertEqual(Samples.pair(.found, key: Samples.otherKey).key, Samples.otherKey)
        XCTAssertNil(Samples.pair(.searching).key, "no key before one was found")
        XCTAssertTrue(Samples.pair(.create).isPin)
        XCTAssertFalse(Samples.pair(.locked).isPin)

        let model = PairingModel(connector: NoConnector(), discovery: NoDiscovery())
        XCTAssertEqual(PairUiState(model).page, .searching, "idle shows as looking (the page isn't open then)")
    }

    /// Phones' sheets close when it locks, so unlocking doesn't bring one back, and a phone's
    /// sheet closes when its row is gone, so the list shows later errors again.
    func testPhonesSheetsCloseWhenTheyNoLongerBelong() throws {
        let open = Samples.phones()
        let old = try XCTUnwrap(open.phones?.last)
        var sheets = PhonesSheets(selected: old.id, adding: true)
        sheets.follow(open)
        XCTAssertEqual(sheets.row(in: open), old)
        XCTAssertTrue(sheets.adding)

        // Link went to the background: both close, and stay closed once Phones is open again.
        sheets.follow(Samples.phones(unlocked: false))
        XCTAssertEqual(sheets, PhonesSheets())
        sheets.follow(open)
        XCTAssertNil(sheets.row(in: open), "no sheet pops back up")
        XCTAssertFalse(sheets.adding)

        // Removed: its sheet closes.
        sheets.selected = old.id
        var removed = open
        removed.phones?.removeAll { $0.id == old.id }
        removed.error = PhonesRules.gone
        sheets.follow(removed)
        XCTAssertNil(sheets.selected)
        // Back on Link (it can't be: removed is removed), its sheet doesn't come back either.
        sheets.follow(open)
        XCTAssertNil(sheets.row(in: open))
    }

    /// Transcripts: the samples' marks, the detail's words and names, and Settings' switch.
    func testTranscriptSamplesAndWords() throws {
        let rows = Samples.recents(names: Samples.contacts).sections.flatMap(\.rows)
        XCTAssertEqual(rows.first { $0.callId == "a2" }?.transcript, .ready)
        XCTAssertEqual(rows.first { $0.callId == "a3" }?.transcript, .pending)
        XCTAssertNil(rows.first { $0.callId == "a7" }?.transcript, "failed shows only in the detail")
        XCTAssertEqual(rows.first { $0.callId == "a7" }?.calls.first?.transcript, .failed, "but the opened row offers it")
        XCTAssertNil(rows.first { $0.callId == "a1" }?.transcript)

        let ready = Samples.transcriptState()
        XCTAssertEqual(ready.title, "Sanne Visser")
        XCTAssertEqual(ready.subtitle, "Today, 19:47 · talked 12 min")
        XCTAssertEqual(ready.turns.map(\.name), ["You", "Sanne Visser", "You", "Sanne Visser", "Sanne Visser", "You"])
        XCTAssertEqual(ready.turns.first?.time, "0:00")
        XCTAssertTrue(ready.shareText?.hasPrefix("Sanne Visser · Today, 19:47 · talked 12 min\n\nSanne belde") == true)
        XCTAssertFalse(String(describing: ready).contains("Sanne belde"), "never the summary in a description")
        XCTAssertNil(Samples.transcriptState(.pending).summary)
        XCTAssertNil(Samples.transcriptState(silent: true).shareText)

        XCTAssertEqual(RecentRowView.transcriptLabel(RecentCall(callId: "x", line: "21:04 · talked 3 min", transcript: .ready), folded: false), "Transcript")
        XCTAssertEqual(RecentRowView.transcriptLabel(RecentCall(callId: "x", line: "21:04 · talked 3 min", transcript: .pending), folded: false), "Transcribing…")
        XCTAssertEqual(RecentRowView.transcriptLabel(RecentCall(callId: "x", line: "21:04 · talked 3 min", transcript: .failed), folded: true), "Transcript · 21:04")

        XCTAssertEqual(Samples.settings.transcripts, TranscriptsUiState(transcripts: Transcripts(enabled: true), vocabulary: "5 names and words"))
        XCTAssertEqual(TranscriptRules.switchTitle, "Transcripts")

        // A person page's calls carry the mark and open the transcript.
        let timeline = Samples.person(Samples.sanne).info.timeline
        XCTAssertEqual(timeline.first { $0.id == "a2" }?.transcriptMark, .ready)
    }

    /// Correcting a transcript: the samples' states, the private descriptions, and the words.
    func testTranscriptEditingSamplesAndWords() {
        let plain = Samples.transcriptState()
        XCTAssertFalse(plain.editable, "an older Link: nothing to correct")
        XCTAssertNil(plain.callerSpelling)
        let editable = Samples.transcriptState(editable: true)
        XCTAssertTrue(editable.editable)
        XCTAssertFalse(editable.summaryUpdating)
        XCTAssertEqual(editable.callerSpelling, "Sanne Visser", "the contact's name, offered, never sent unasked")
        XCTAssertNil(Samples.transcriptState(editable: true, caller: false).callerSpelling)
        XCTAssertNil(Samples.transcriptState(.pending, editable: true).callerSpelling)
        XCTAssertFalse(Samples.transcriptState(.pending, editable: true).editable, "only a ready transcript")
        let updating = Samples.transcriptState(updating: true)
        XCTAssertTrue(updating.summaryUpdating)
        XCTAssertNil(updating.summary)
        XCTAssertTrue(updating.showsSummary, "the card says the summary is on its way")
        XCTAssertNil(updating.shareText)
        var retry = editable
        retry.summary = nil
        XCTAssertTrue(retry.showsSummary, "regeneration stays available after a failed refresh")
        XCTAssertFalse(String(describing: editable).contains("Sanne"), "never a name or text in a description")

        XCTAssertEqual(Samples.vocabulary.terms, ["De Linden", "Lindenlaan", "Odido", "Sanne Visser", "Zuidplaspolder"])
        XCTAssertEqual(VocabularyUiState(terms: ["b", "A"]).terms, ["A", "b"], "alphabetically")
        XCTAssertFalse(String(describing: Samples.vocabulary).contains("Odido"))
        XCTAssertTrue(VocabularyUiState(editable: false, loading: true).firstLoad)
        XCTAssertFalse(Samples.vocabulary.firstLoad)
        XCTAssertEqual(TranscriptEditRules.suggestedSpelling(original: Samples.editTurn.text, corrected: "Neem jij het toetje mee?"), "toetje")
        XCTAssertEqual(TranscriptEditRules.addCallerTitle("Sanne Visser"), "Spell Sanne Visser this way?")
    }

    func testTheVocabularyOpensFromSettings() {
        var nav = HomeNavigation()
        nav.push(.settings, split: false)
        nav.push(.vocabulary, split: false)
        XCTAssertEqual(nav.contacts, [.settings, .vocabulary])
        XCTAssertEqual(nav.top(split: false), .vocabulary)
    }

    /// The contract's call the assistant couldn't answer (`assistant_failed` before it answered,
    /// no assistant part): a missed call that says so, never "declined" and never a promise of
    /// voicemail; with the assistant's part, the same end means it stopped working.
    func testACallTheAssistantCouldntAnswerIsMissed() throws {
        var dir = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
        while !FileManager.default.fileExists(atPath: dir.appendingPathComponent("server/callsvc/api/fixtures").path) {
            XCTAssertNotEqual(dir.path, "/", "no server/callsvc/api/fixtures above \(#filePath)")
            if dir.path == "/" { return }
            dir.deleteLastPathComponent()
        }
        func fixture(_ name: String) throws -> Data {
            try Data(contentsOf: dir.appendingPathComponent("server/callsvc/api/fixtures/\(name)"))
        }

        // The ring ends as a missed call.
        var view = try LinkJSON.decode(CallView.self, from: try fixture("call_inbound_assistant_unanswered.json"))
        XCTAssertNil(view.assistant)
        let end = CallRules.end(of: view)
        XCTAssertEqual(end, CallEnd("Missed call", "the assistant couldn't answer", missed: true))
        XCTAssertEqual(CallRules.systemReason(of: view), .remoteEnded)
        XCTAssertEqual(Samples.assistantUnanswered.end, end, "the shots show the fixture's end")
        view.assistant = CallAssistant(answeredAt: "2026-12-10T21:04:10Z")
        XCTAssertEqual(CallRules.end(of: view).detail, "the assistant stopped working")

        // Recents: a missed call from a withheld number, with no call back.
        let history = try LinkJSON.decode(HistoryResponse.self, from: try fixture("history_response_assistant_unanswered.json"))
        let entry = try XCTUnwrap(history.entries.first)
        XCTAssertNil(entry.assistant)
        let row = RecentsRules.row(entry, selfDeviceId: Samples.selfDeviceId, seenUpTo: Samples.seenUpTo, calendar: Samples.calendar, names: Samples.contacts)
        XCTAssertEqual(row.title, "Withheld number")
        XCTAssertEqual(row.icon, .missed)
        XCTAssertTrue(row.missed)
        XCTAssertEqual(row.subtitle, "Missed · 22:04 · assistant couldn't answer")
        XCTAssertEqual(row.summary, "Missed · assistant couldn't answer")
        // The phones may never have rung: opened, the row says when, and why only once.
        XCTAssertEqual(row.detail, "Today, 22:04")
        XCTAssertEqual(row.calls.map(\.line), ["22:04 · the assistant couldn't answer"])
        XCTAssertTrue(row.wrapsSummary, "read whole on a narrow screen, not cut to “assistant couldn't…”")
        XCTAssertNil(row.callBack)
        XCTAssertNil(FollowUpRules.suggestedCallBack(entry), "never a withheld caller")
        for text in [row.subtitle, row.summary, row.detail, end.detail ?? ""] + row.calls.map(\.line) {
            XCTAssertFalse(text.localizedCaseInsensitiveContains("declined"), text)
            XCTAssertFalse(text.localizedCaseInsensitiveContains("voicemail"), text)
            XCTAssertFalse(text.localizedCaseInsensitiveContains("rang"), text)
        }

        // The sample beside the assistant's calls: missed, while r4 (it answered, then stopped
        // working) stays the assistant's.
        let rows = Samples.recents(names: Samples.contacts, assistant: true, unanswered: true).sections.flatMap(\.rows)
        XCTAssertEqual(Array(rows.map(\.callId).prefix(3)), ["r1", "u1", "a1"], "in its place by time")
        let sample = try XCTUnwrap(rows.first { $0.callId == "u1" })
        XCTAssertEqual(sample.summary, row.summary)
        XCTAssertEqual(sample.detail, "Today, 21:14")
        let failed = try XCTUnwrap(rows.first { $0.callId == "r4" })
        XCTAssertEqual(failed.icon, .assistant)
        XCTAssertTrue(failed.detail.hasSuffix("the assistant stopped working"), failed.detail)
        // Only that reason wraps: every other row keeps its one line.
        XCTAssertTrue(sample.wrapsSummary)
        XCTAssertEqual(rows.filter(\.wrapsSummary).map(\.callId), ["u1"])
        let quiet = Samples.recents(names: Samples.contacts, quietHours: true).sections.flatMap(\.rows)
        XCTAssertFalse(quiet.contains(where: \.wrapsSummary), "“Missed · quiet hours · Mobile” stays as it was")

        // A call declined on this phone is still declined.
        let declined = try XCTUnwrap(rows.first { $0.callId == "a6" })
        XCTAssertEqual(declined.icon, .declined)
        XCTAssertTrue(declined.subtitle.hasPrefix("Declined on this phone"), declined.subtitle)
    }

    /// Link AI's cards: an earlier answer's budget warning goes once the rate is 0 (the page says
    /// the budget needs a rate instead), and the same warning with a rate stays.
    func testACachedBudgetWarningGoesWithoutARate() {
        var noRate = Samples.aiSettings
        noRate.rateCentsPerMinute = 0
        XCTAssertEqual(Samples.linkAI(settings: noRate, issues: ["budget_warning"], estimatedCents: 850).warnings, [])
        XCTAssertTrue(AIRules.budgetWithoutRate(noRate))
        var off = Samples.aiSettings
        off.budgetCents = 0
        XCTAssertEqual(Samples.linkAI(settings: off, issues: ["budget_warning", "summaries_failing"], estimatedCents: 850).warnings, [.summariesFailing])
        XCTAssertEqual(Samples.linkAI(issues: ["openai_unavailable", "summaries_failing", "budget_warning"], estimatedCents: 850).warnings, [
            .openaiUnavailable, .summariesFailing, .budgetWarning,
        ])
    }

    /// Follow up's samples: Call back on the number Sanne called from, the sample summary's day
    /// without a date (check it), a summary with a clear date, and the summary only when added.
    func testFollowUpSamples() throws {
        let state = try XCTUnwrap(Samples.transcriptState().followUp)
        XCTAssertEqual(state.callBack, FollowUpRules.CallBack(number: "+31612345678", source: .caller))
        XCTAssertEqual(FollowUpRules.callBackLine(try XCTUnwrap(state.callBack)), "Call back uses 06 1234 5678, the number that called.")
        XCTAssertEqual(FollowUpRules.callBackTitle(try XCTUnwrap(state.callBack), caller: state.caller), "Call Sanne Visser back?")
        // The assistant card's Call back: the message's number, named by itself.
        let message = try XCTUnwrap(FollowUpRules.suggestedCallBack(message: Samples.assistantDetailState().assistant?.callbackNumber, caller: nil))
        XCTAssertEqual(FollowUpRules.callBackTitle(message, caller: "Eva Mulder"), "Call 06 5566 7788?")
        // It is the call's one suggestion, as Follow up's, also without a summary.
        let eva = Samples.assistantDetailState()
        XCTAssertNil(eva.summary)
        XCTAssertEqual(eva.followUp?.callBack, FollowUpRules.CallBack(number: "+31655667788", source: .message))
        XCTAssertEqual(eva.assistant?.message, true)
        XCTAssertNil(eva.assistant?.callbackRefused)
        // A number Link won't call: the button calls the number Eva called from, says so, and asks first.
        let other = Samples.assistantDetailState(callback: "0900 1234567")
        let fallback = try XCTUnwrap(other.followUp?.callBack)
        XCTAssertEqual(fallback, FollowUpRules.CallBack(number: "+31655667788", source: .caller))
        XCTAssertEqual(other.assistant?.callbackRefused, "Premium-rate numbers can't be called from Link.")
        XCTAssertTrue(FollowUpRules.fallsBack(message: other.assistant?.callbackNumber, callBack: fallback))
        XCTAssertEqual(FollowUpRules.fallbackButton(fallback), "Call 06 5566 7788 instead")
        XCTAssertEqual(FollowUpRules.callBackTitle(fallback, caller: try XCTUnwrap(other.followUp?.caller)), "Call Eva Mulder back?")
        // No number in the message: a plain Call back on the number she called from.
        let none = Samples.assistantDetailState(callback: "")
        XCTAssertNil(none.assistant?.callbackDisplay)
        XCTAssertEqual(none.followUp?.callBack?.source, .caller)
        XCTAssertFalse(FollowUpRules.fallsBack(message: none.assistant?.callbackNumber, callBack: none.followUp?.callBack))
        // Not a message: no Call back on the card (the summary's Follow up has it).
        XCTAssertEqual(Samples.assistantDetailState(entryId: "r3").assistant?.message, false)

        let reminder = Samples.followUpDraft(.reminder)
        XCTAssertEqual(reminder.suggestion, .doubt(.relative))
        XCTAssertEqual(reminder.start, Timestamp.parse("2026-12-11T08:00:00Z"), "tomorrow at 09:00 until Alex changes it")
        XCTAssertEqual(reminder.title, "Follow up with Sanne Visser")
        XCTAssertFalse(reminder.includeSummary)
        XCTAssertEqual(reminder.savedNotes, reminder.notes)
        XCTAssertFalse(reminder.savedNotes.contains("toetje"), "the summary stays out by default")

        let event = Samples.followUpDraft(.event, dated: true)
        XCTAssertEqual(event.suggestion, .fromSummary)
        XCTAssertEqual(event.start, Timestamp.parse("2026-12-13T17:00:00Z"))
        XCTAssertEqual(event.end, Timestamp.parse("2026-12-13T19:00:00Z"))
        // 02:30 on the night the clocks go back, and an appointment there isn't: neither is filled in.
        let clockChange = Samples.followUpDraft(.event, from: Samples.clockChangeSummary)
        XCTAssertEqual(clockChange.suggestion, .doubt(.repeated))
        XCTAssertEqual(clockChange.start, Timestamp.parse("2026-12-11T08:00:00Z"))
        XCTAssertEqual(Samples.followUpDraft(.event, from: Samples.noAppointmentSummary).suggestion, .doubt(.negated))
        var twice = clockChange
        twice.start = try XCTUnwrap(Timestamp.parse("2030-10-27T00:30:00Z"))
        twice.end = try XCTUnwrap(Timestamp.parse("2030-10-27T02:00:00Z"))
        XCTAssertEqual(FollowUpRules.check(twice, zone: Samples.timeZone), FollowUpRules.repeatedStart)

        let added = Samples.followUpDraft(.event, dated: true, summary: true)
        XCTAssertTrue(added.savedNotes.hasPrefix(Samples.datedSummary), added.redacted)
        XCTAssertTrue(added.savedNotes.hasSuffix(added.notes), added.redacted)
    }

    /// The assistant: Recents' rows and buttons, the detail's message, Settings' section and
    /// the screened ring, from the samples.
    func testAssistantSamplesAndWords() throws {
        let rows = Samples.recents(names: Samples.contacts, assistant: true).sections.flatMap(\.rows)
        let message = try XCTUnwrap(rows.first { $0.callId == "r1" })
        XCTAssertEqual(message.icon, .assistant)
        XCTAssertTrue(message.urgent)
        XCTAssertFalse(message.missed, "the assistant's calls are never missed calls")
        XCTAssertTrue(message.summary.hasPrefix("Message from Eva Mulder"), message.summary)
        XCTAssertEqual(message.calls.first?.assistant, .message)
        XCTAssertEqual(RecentRowView.transcriptLabel(try XCTUnwrap(message.calls.first), folded: false), "Read message")
        XCTAssertEqual(RecentRowView.detailSymbol(try XCTUnwrap(message.calls.first)), CallSymbol.assistant)

        let putThrough = try XCTUnwrap(rows.first { $0.callId == "r2" })
        XCTAssertEqual(putThrough.icon, .incoming)
        XCTAssertFalse(putThrough.urgent)
        XCTAssertTrue(putThrough.summary.hasPrefix("Put through"), putThrough.summary)
        XCTAssertEqual(RecentRowView.transcriptLabel(try XCTUnwrap(putThrough.calls.first), folded: true), "Assistant · 20:40")
        XCTAssertEqual(rows.first { $0.callId == "r3" }?.summary.hasPrefix("No message"), true)
        XCTAssertEqual(rows.first { $0.callId == "r4" }?.summary.hasPrefix("Assistant failed"), true)
        XCTAssertEqual(
            RecentRowView.transcriptLabel(RecentCall(callId: "x", line: "21:04", transcript: .pending, assistant: .noMessage), folded: false),
            "Transcribing…", "only a message comes before the transcript's state"
        )

        let detail = Samples.assistantDetailState()
        XCTAssertEqual(detail.title, "Eva Mulder")
        XCTAssertEqual(detail.assistant?.title, "The assistant took a message")
        XCTAssertEqual(detail.assistant?.name, "Eva Mulder")
        XCTAssertEqual(detail.assistant?.callbackNumber, "+31655667788")
        XCTAssertEqual(detail.assistant?.callbackDisplay, "06 5566 7788")
        XCTAssertEqual(detail.assistant?.urgent, true)
        XCTAssertEqual(detail.turns.first?.name, "Assistant")
        XCTAssertNil(Samples.assistantTranscript.summary, "an assistant's transcript has no summary (contract 4.16)")
        XCTAssertNil(detail.summary, "the message stands in for the summary")
        XCTAssertFalse(String(describing: detail).contains("Eva"), "never a name in a description")
        XCTAssertFalse(String(describing: detail.assistant).contains("afspraak"), "never a reason in a description")
        let none = Samples.assistantDetailState(entryId: "r3")
        XCTAssertEqual(none.assistant, AssistantDetail(title: "The assistant answered; no message"))
        XCTAssertEqual(none.followUp?.callBack?.source, .caller, "the summary's Follow up still offers the number that called")
        XCTAssertEqual(none.phase, .notFound)

        XCTAssertEqual(
            Samples.settings.receptionist?.receptionist,
            Receptionist(enabled: true, answerAfterS: 12, duringQuietHours: false, available: true, spamToAssistant: false)
        )
        XCTAssertEqual(Samples.assistantCall, "The assistant is answering · Anna de Vries")
        XCTAssertEqual(CallSymbol.row(.assistant), CallSymbol.assistant)
        XCTAssertEqual(CallSymbol.small(.assistant), CallSymbol.assistant)
    }

    /// The `assistant.message` notification opens the call's detail: over Recents folded,
    /// on the right with Recents on the left unfolded.
    func testAnAssistantMessageOpensTheCallsDetail() {
        var nav = HomeNavigation(tab: .messages, contacts: [.settings], messages: [.conversation("+31612345678")])
        nav.openCall("r1", split: false)
        XCTAssertEqual(nav.tab, .recents)
        XCTAssertEqual(nav.recents, [.transcript("r1")])
        XCTAssertEqual(nav.contacts, [.settings], "other tabs keep their screens")
        nav = HomeNavigation(list: .messages, detail: [.conversation("+31612345678")])
        nav.openCall("r1", split: true)
        XCTAssertEqual(nav.list, .recents)
        XCTAssertEqual(nav.detail, [.transcript("r1")])
    }

    /// The assistant's call: the `assistant.answered` notification opens its view over Recents
    /// (on the right unfolded); once the call is over its detail takes the place.
    func testTheAssistantsCallOpensAndGivesWayToItsDetail() {
        var nav = HomeNavigation(tab: .messages, contacts: [.settings], messages: [.conversation("+31612345678")])
        nav.openAssistantCall("r9", split: false)
        XCTAssertEqual(nav.tab, .recents)
        XCTAssertEqual(nav.recents, [.assistantCall("r9")])
        XCTAssertEqual(nav.contacts, [.settings])
        nav.replace(.assistantCall("r9"), with: .transcript("r9"))
        XCTAssertEqual(nav.recents, [.transcript("r9")])
        XCTAssertEqual(nav.contacts, [.settings], "nothing else changes")

        nav = HomeNavigation(list: .messages, detail: [.conversation("+31612345678")])
        nav.openAssistantCall("r9", split: true)
        XCTAssertEqual(nav.list, .recents)
        XCTAssertEqual(nav.detail, [.assistantCall("r9")])
        nav.replace(.assistantCall("r1"), with: .transcript("r1"))
        XCTAssertEqual(nav.detail, [.assistantCall("r9")], "another call's view stays")
    }

    /// A WhatsApp notification opens its chat on Messages (on the right unfolded); the chat in
    /// front is the one Link reads, and Messages counts as shown while it is.
    func testAWhatsAppChatOpensOnMessages() {
        var nav = HomeNavigation(tab: .recents, contacts: [.settings])
        nav.openWhatsApp(Samples.waAnna, split: false)
        XCTAssertEqual(nav.tab, .messages)
        XCTAssertEqual(nav.messages, [.whatsappChat(Samples.waAnna)])
        XCTAssertEqual(nav.contacts, [.settings], "other tabs keep their screens")
        XCTAssertEqual(nav.visibleChat(split: false), Samples.waAnna)
        XCTAssertNil(nav.visiblePeer(split: false), "a WhatsApp chat isn't a texts conversation")
        XCTAssertTrue(nav.messagesVisible(split: false))

        nav = HomeNavigation(list: .contacts, detail: [.person(Samples.sanne)])
        nav.openWhatsApp(Samples.waAnna, split: true)
        XCTAssertEqual(nav.list, .messages)
        XCTAssertEqual(nav.detail, [.whatsappChat(Samples.waAnna)])
        XCTAssertEqual(nav.visibleChat(split: true), Samples.waAnna)

        // Settings › WhatsApp over the chat: the chat is no longer in front.
        nav.push(.whatsappSettings, split: true)
        XCTAssertNil(nav.visibleChat(split: true))
    }

    /// The lane switch replaces the chat in front with the same person's other lane, and the
    /// Back button still goes to the list.
    func testTheLaneSwitchSwapsTheChatInPlace() {
        var nav = HomeNavigation(tab: .messages, messages: [.whatsappChat(Samples.waAnna)])
        nav.replaceTop(with: .conversation(Samples.annaNumber), split: false)
        XCTAssertEqual(nav.messages, [.conversation(Samples.annaNumber)])
        nav.replaceTop(with: .whatsappChat(Samples.waAnna), split: false)
        XCTAssertEqual(nav.messages, [.whatsappChat(Samples.waAnna)])
    }

    /// Design B's samples: separate counts, teal WhatsApp rows in order, no made-up statuses.
    func testWhatsAppSamplesKeepTheLanesApart() throws {
        let state = Samples.whatsappMessages()
        let wa = try XCTUnwrap(state.whatsapp)
        XCTAssertEqual(wa.unread, 3)
        XCTAssertEqual(wa.textsUnread, Samples.smsUnread)
        XCTAssertEqual(wa.rows.map(\.title), ["Anna de Vries", "Milo Janssen", "Texel weekend", "Noor Bakker", "Lotte Visser"])
        XCTAssertFalse(state.rows.isEmpty, "the texts are still there, in their own lane")
        XCTAssertNil(Samples.messages().whatsapp, "without WhatsApp Messages is as before")

        let chat = Samples.whatsappChat()
        XCTAssertEqual(chat.smsPeer, Samples.annaNumber, "Anna's direct chat can switch to her texts")
        XCTAssertNil(Samples.whatsappGroup().smsPeer, "a group never becomes a text")
        XCTAssertNil(Samples.whatsappGroup().callNumber, "a group has no call button")

        let offline = Samples.whatsappChat(state: "disconnected", draft: "Which side?")
        XCTAssertFalse(offline.canSend, "only connected sends")
        XCTAssertEqual(offline.quickReplies, [], "no quick replies while it can't send")
        XCTAssertEqual(Samples.whatsappChat().quickReplies, [], "no fixed replies: only Link's, once turned on")
        XCTAssertFalse(offline.canSendPhotos, "photos only while connected")
        XCTAssertFalse(Samples.whatsappChat(state: "paused", draft: "Hi").canSend)
        XCTAssertTrue(Samples.whatsappChat(draft: "Hi").canSend)
    }

    /// Photos are drawn only from JPEGs within Link's limits, picked ones go small and without
    /// metadata, and a bubble keeps the photo's shape.
    func testWhatsAppPhotosAreCheckedAndMadeSmall() throws {
        let canal = Samples.sampleCanalPhoto
        XCTAssertTrue(WhatsAppPhotoRules.acceptable(canal))
        let thumb = try XCTUnwrap(WhatsAppImages.image(canal, maxPixel: 300, id: "t"))
        XCTAssertLessThanOrEqual(max(thumb.size.width * thumb.scale, thumb.size.height * thumb.scale), 300)
        XCTAssertNil(WhatsAppImages.image(Data("not a picture".utf8), maxPixel: 300, id: "u"))
        // The decoded cache serves a picture only for the very bytes it came from.
        XCTAssertNotEqual(
            WhatsAppImages.key(canal, maxPixel: 300, id: "wm_x"), WhatsAppImages.key(Samples.sampleBridgePhoto, maxPixel: 300, id: "wm_x")
        )
        // A big picture, as the camera makes it: no larger than 2048 on its longer side.
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        let big = UIGraphicsImageRenderer(size: CGSize(width: 4032, height: 3024), format: format).image { ctx in
            UIColor.systemTeal.setFill()
            ctx.fill(CGRect(x: 0, y: 0, width: 4032, height: 3024))
        }
        let jpeg = try XCTUnwrap(WhatsAppImages.prepare(big))
        XCTAssertTrue(WhatsAppPhotoRules.acceptable(jpeg))
        XCTAssertEqual(WhatsAppPhotoRules.jpegSize(jpeg)?.width, 2048)
        XCTAssertEqual(WhatsAppPhotoRules.jpegSize(jpeg)?.height, 1536)
        // From the library's data (a PNG here): a JPEG, small enough, without the original's metadata.
        let png = try XCTUnwrap(big.pngData())
        let fromLibrary = try XCTUnwrap(WhatsAppImages.prepare(png))
        XCTAssertEqual(WhatsAppPhotoRules.jpegSize(fromLibrary)?.width, 2048)
        let source = try XCTUnwrap(CGImageSourceCreateWithData(fromLibrary as CFData, nil))
        let properties = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any]
        XCTAssertNil(properties?[kCGImagePropertyGPSDictionary], "no place goes with it")
        // Bubbles keep the photo's shape within bounds.
        XCTAssertEqual(WhatsAppImages.bubbleSize(canal).height, 171)
        XCTAssertEqual(WhatsAppImages.bubbleSize(Samples.sampleBridgePhoto).height, 304)
        XCTAssertEqual(WhatsAppImages.bubbleSize(nil).height, 171)
        // The viewer finds a photo by its id while its bubble is there, and nothing once it went.
        let chat = Samples.whatsappChat(photos: true)
        XCTAssertNotNil(chat.photoBubble(Samples.whatsappAnnaPhotos[0].messageId)?.photo?.data)
        XCTAssertNil(Samples.whatsappChat().photoBubble(Samples.whatsappAnnaPhotos[0].messageId))
    }

    /// New message by WhatsApp keeps a text with the number it was written for: picking
    /// someone else puts it aside, and it comes back with that number.
    func testANewWhatsAppTextStaysWithItsNumber() {
        let typing = Typing()
        typing.newWhatsAppDraft = "Before a number"
        typing.retargetNewWhatsApp("06 1234 5678")
        XCTAssertEqual(typing.newWhatsAppDraft, "Before a number", "typed before any number: it goes with the first")
        typing.newWhatsAppDraft = "For Anna"
        typing.retargetNewWhatsApp("06 4567 8901")
        XCTAssertEqual(typing.newWhatsAppTo, "06 4567 8901")
        XCTAssertEqual(typing.newWhatsAppDraft, "", "never to someone else")
        typing.newWhatsAppDraft = "For Noor"
        typing.retargetNewWhatsApp("+31 6 1234 5678")
        XCTAssertEqual(typing.newWhatsAppDraft, "For Anna", "the same number, however it's written")
        typing.retargetNewWhatsApp("+31 6 1234 5678")
        XCTAssertEqual(typing.newWhatsAppDraft, "For Anna", "the same person: nothing moves")
        XCTAssertEqual(typing.newWhatsAppDrafts, ["+31645678901": "For Noor"])
    }

    /// New message's two sides: "To" goes along only to an empty side, and texts never cross.
    func testNewMessagesSidesKeepTheirOwnPersonAndText() {
        let typing = Typing()
        typing.newTo = "06 1234 5678"
        typing.newDraft = "A text for Anna"
        typing.carryToWhatsApp()
        XCTAssertEqual(typing.newWhatsAppTo, "06 1234 5678", "an empty WhatsApp side takes the number")
        XCTAssertEqual(typing.newWhatsAppDraft, "", "not the text")

        typing.newWhatsAppTo = "06 4567 8901"
        typing.newWhatsAppDraft = "A WhatsApp for Noor"
        typing.carryToTexts()
        XCTAssertEqual(typing.newTo, "06 1234 5678", "the Text side keeps its person")
        XCTAssertEqual(typing.newDraft, "A text for Anna")
        typing.newTo = "06 2345 6789"
        typing.carryToWhatsApp()
        XCTAssertEqual(typing.newWhatsAppTo, "06 4567 8901", "the WhatsApp side keeps its person")
        XCTAssertEqual(typing.newWhatsAppDraft, "A WhatsApp for Noor")

        let empty = Typing()
        empty.newWhatsAppTo = "06 4567 8901"
        empty.carryToTexts()
        XCTAssertEqual(empty.newTo, "06 4567 8901")
    }

    /// Not on WhatsApp › Text instead: the text goes to that number's own texts, unsent, never
    /// onto Text's New message for someone else; a number SMS refuses keeps it here.
    func testTextInsteadMovesTheTextToThatNumbersTexts() {
        let typing = Typing()
        typing.newTo = "06 2345 6789"
        typing.newDraft = "For Milo"
        typing.drafts["+31645678901"] = "Earlier"
        typing.newWhatsAppTo = "06 4567 8901"
        typing.newWhatsAppDraft = "See you at 8"
        XCTAssertEqual(typing.moveNewWhatsAppToTexts(), "+31645678901")
        XCTAssertEqual(typing.drafts["+31645678901"], WhatsAppText.appendDraft("Earlier", "See you at 8"))
        XCTAssertTrue(typing.movedToTexts.contains("+31645678901"))
        XCTAssertEqual(typing.newWhatsAppDraft, "")
        XCTAssertEqual(typing.newTo, "06 2345 6789", "Text's New message is untouched")
        XCTAssertEqual(typing.newDraft, "For Milo")
        XCTAssertEqual(typing.messagesLane, .texts)

        // A number WhatsApp takes but SMS doesn't (abroad, in the pilot): the text stays here.
        let abroad = Typing()
        abroad.newWhatsAppTo = "+49 151 23456789"
        abroad.newWhatsAppDraft = "Hi"
        XCTAssertNotNil(WhatsAppRules.normalizeNumber(abroad.newWhatsAppTo))
        XCTAssertNil(abroad.moveNewWhatsAppToTexts())
        XCTAssertEqual(abroad.newWhatsAppProblem, "Only Dutch numbers are supported.", "SMS's own rules say why")
        XCTAssertEqual(abroad.newWhatsAppDraft, "Hi", "the text stays")
        XCTAssertNil(abroad.drafts["+4915123456789"])
    }

    /// Link answered a send by number: New message follows it only while it shows that number.
    func testNewMessageFollowsAnAnsweredSendOnlyForItsNumber() {
        let typing = Typing()
        typing.newWhatsAppTo = "06 1234 5678"
        let started = WhatsAppStartedChat(key: "0f1e2d3c-4b5a-4968-8778-695a4b3c2d1e", to: "+31645678901", chatId: Samples.waAnna)
        XCTAssertFalse(typing.followStartedChat(started), "another number on screen: it stays")
        XCTAssertEqual(typing.newWhatsAppTo, "06 1234 5678")
        typing.newWhatsAppTo = "06 4567 8901"
        typing.newWhatsAppDraft = "One more thing"
        XCTAssertFalse(typing.followStartedChat(started))
        typing.retargetNewWhatsApp("06 1234 5678")
        XCTAssertTrue(typing.newWhatsAppDraft.isEmpty)
        typing.retargetNewWhatsApp("06 4567 8901")
        XCTAssertEqual(typing.newWhatsAppDraft, "One more thing")
        typing.newWhatsAppDraft = ""
        XCTAssertTrue(typing.followStartedChat(started))
        XCTAssertEqual(typing.newWhatsAppTo, "")
    }

    /// WhatsApp's session ended: what was typed and opened for it goes; the texts stay.
    func testTheEndOfWhatsAppsSessionClosesItsScreensAndText() {
        let typing = Typing()
        typing.newWhatsAppTo = "06 4567 8901"
        typing.newWhatsAppDraft = "private"
        typing.newWhatsAppDrafts = ["+31612345678": "private too"]
        typing.whatsappProblems = [Samples.waAnna: "x"]
        typing.messagesQuery = "texel"
        typing.drafts["+31612345678"] = "a text"
        typing.forgetWhatsApp()
        XCTAssertEqual(typing.newWhatsAppTo, "")
        XCTAssertEqual(typing.newWhatsAppDraft, "")
        XCTAssertTrue(typing.newWhatsAppDrafts.isEmpty)
        XCTAssertTrue(typing.whatsappProblems.isEmpty)
        XCTAssertEqual(typing.messagesQuery, "")
        XCTAssertEqual(typing.drafts["+31612345678"], "a text", "texts aren't WhatsApp's")

        var nav = HomeNavigation(tab: .messages, contacts: [.settings, .whatsappNew], messages: [.whatsappChat(Samples.waAnna), .whatsappSettings])
        nav.closeWhatsApp()
        XCTAssertEqual(nav.messages, [])
        XCTAssertEqual(nav.contacts, [.settings])
        nav = HomeNavigation(list: .messages, detail: [.conversation(Samples.annaNumber), .whatsappChat(Samples.waAnna)])
        nav.closeWhatsApp()
        XCTAssertEqual(nav.detail, [.conversation(Samples.annaNumber)])
    }

    /// A WhatsApp row for Settings: the summary words follow the connection.
    func testTheWhatsAppSettingsRowFollowsTheConnection() {
        XCTAssertEqual(WhatsAppRowState(.connected(syncing: false)).summary, "Linked to your primary phone")
        XCTAssertFalse(WhatsAppRowState(.connected(syncing: false)).attention)
        XCTAssertTrue(WhatsAppRowState(.paused).attention)
        XCTAssertTrue(WhatsAppRowState(.offline).attention)
        XCTAssertEqual(WhatsAppRowState(.notLinked).summary, "Not linked")
        XCTAssertEqual(WhatsAppRowState(.unavailable).summary, "Not available on Link")
        XCTAssertTrue(WhatsAppRowState(.unavailable).attention)
    }

    /// A Resume from Messages or a chat belongs to where it was tapped: the WhatsApp lane of
    /// Messages' own list, or the chat in front. Anything else is another place.
    func testWhereAResumeFromMessagesBelongs() {
        let lane = HomeNavigation(tab: .messages)
        XCTAssertEqual(lane.whatsappResumeScope(split: false, lane: .whatsapp), "lane|")
        XCTAssertEqual(lane.whatsappResumeScope(split: false, lane: .texts), "|", "the Texts lane has no Resume")
        let chat = HomeNavigation(tab: .messages, messages: [.whatsappChat(Samples.waAnna)])
        XCTAssertEqual(chat.whatsappResumeScope(split: false, lane: .whatsapp), "|" + Samples.waAnna, "the chat over the lane")
        var settings = chat
        settings.push(.whatsappSettings, split: false)
        XCTAssertEqual(settings.whatsappResumeScope(split: false, lane: .whatsapp), "|", "Settings over the chat")
        XCTAssertEqual(HomeNavigation(tab: .contacts).whatsappResumeScope(split: false, lane: .whatsapp), "|")
        let unfolded = HomeNavigation(tab: .messages, list: .messages, detail: [.whatsappChat(Samples.waAnna)])
        XCTAssertEqual(unfolded.whatsappResumeScope(split: true, lane: .whatsapp), "lane|" + Samples.waAnna, "both, side by side")
        let other = HomeNavigation(tab: .messages, list: .messages, detail: [.whatsappChat(Samples.waTexel)])
        XCTAssertNotEqual(other.whatsappResumeScope(split: true, lane: .whatsapp), unfolded.whatsappResumeScope(split: true, lane: .whatsapp))
    }

    /// The samples use Link's own states, and offer only what each state allows: no Link WhatsApp
    /// while Link's WhatsApp is unavailable or holds another account, Resume only paused.
    func testWhatsAppSamplesOfferOnlyWhatTheStateAllows() throws {
        for state in WhatsAppState.allCases.map(\.rawValue) {
            let lane = try XCTUnwrap(Samples.whatsappMessages(state: state).whatsapp)
            let canLink = ["unlinked", "linking", "account_mismatch", "logged_out"].contains(state)
            XCTAssertEqual(lane.unusable?.canLink ?? false, canLink, state)
            XCTAssertEqual(Samples.whatsappChat(state: state).canLink, canLink, state)
            XCTAssertEqual(Samples.whatsappNew(state: state).canLink, canLink, state)
            XCTAssertEqual(Samples.whatsappSettings(state).unusable?.canLink ?? false, canLink, state)
        }
        XCTAssertEqual(Samples.whatsappMessages(state: "unavailable").whatsapp?.connection, .unavailable)
        XCTAssertEqual(Samples.whatsappMessages(state: "unavailable", kept: true).whatsapp?.rows.isEmpty, false, "kept chats show")
        XCTAssertEqual(Samples.whatsappSettings("unavailable").unusable?.hero, "Not available")
        XCTAssertEqual(Samples.whatsappSettings("account_mismatch", mismatchHeld: true).unusable?.canLink, false)
        XCTAssertEqual(Samples.whatsappSettings("account_mismatch").unusable?.canLink, true, "a refused scan: scan again")
    }

    func testTheAssistantsCallSamplesAndWords() {
        let live = Samples.liveCall()
        XCTAssertEqual(live.who, "Anna de Vries")
        XCTAssertEqual(live.numberLine, "06 2345 6789 · Mobile")
        XCTAssertEqual(live.turns.map(\.name).first, "Assistant")
        XCTAssertEqual(live.turns.last?.final, false, "the last turn is still being said")
        XCTAssertTrue(live.canPickUp)
        XCTAssertNil(live.footer)
        XCTAssertFalse(String(describing: live).contains("Anna"), "never a name in a description")
        XCTAssertFalse(String(describing: live).contains("taart"), "never what is said")
        XCTAssertEqual(Samples.liveCall(.screening).footer, "Your phones ring now.")
        XCTAssertEqual(Samples.liveCall(.unreachable).footer, ReceptionistRules.liveUnreachable)
        XCTAssertFalse(Samples.liveCall(.ended).canPickUp)
        XCTAssertTrue(live.showsPickUp)
        XCTAssertTrue(Samples.liveCall(canPickUp: false, pickupError: "Another call is using the line.").showsPickUp, "dimmed, with why")
        let older = Samples.liveCall(pickUpOffered: false)
        XCTAssertFalse(older.canPickUp)
        XCTAssertFalse(older.showsPickUp, "an older Link can't hand the call over: no button")
        XCTAssertNil(older.footer)
        XCTAssertEqual(Samples.pickingUp.pickup, true)
        XCTAssertEqual(CallText.status(Samples.pickingUp, now: Samples.now), "Picking up…")
        XCTAssertTrue(CallText.showsIncomingScreen(Samples.pickupBack), "a pick-up that didn't connect ends like an unanswered ring")
        XCTAssertEqual(ReceptionistRules.declineTitle, "Decline sends to the assistant")
        XCTAssertEqual(Samples.settings.receptionist?.declineToAssistant, true, "on by default")
        XCTAssertEqual(Samples.keypadTranscribe.transcribe, true)
        XCTAssertNil(Samples.keypad.transcribe, "hidden without transcripts")
    }

    /// A transcript opens over Recents folded, and on the right unfolded.
    func testTranscriptsOpenOverRecentsOrOnTheRight() {
        var nav = HomeNavigation(tab: .recents)
        nav.push(.transcript("a2"), split: false)
        XCTAssertEqual(nav.recents, [.transcript("a2")])
        XCTAssertEqual(nav.top(split: false), .transcript("a2"))
        nav = HomeNavigation(list: .recents)
        nav.show(.transcript("a2"), split: true)
        XCTAssertEqual(nav.detail, [.transcript("a2")])
        nav = HomeNavigation(detail: [.person(Samples.sanne)])
        nav.push(.transcript("a2"), split: true)
        XCTAssertEqual(nav.detail, [.person(Samples.sanne), .transcript("a2")])
    }

    /// Settings › Phones goes over Settings, on the tab's stack or on the right.
    func testPhonesOpenOverSettings() {
        var nav = HomeNavigation(contacts: [.settings])
        nav.push(.phones, split: false)
        XCTAssertEqual(nav.contacts, [.settings, .phones])
        XCTAssertEqual(nav.top(split: false), .phones)
        nav = HomeNavigation(detail: [.settings])
        nav.push(.phones, split: true)
        XCTAssertEqual(nav.detail, [.settings, .phones])
    }

    func testLeavingSettingsOrChoosingAnotherPageDiscardsALateUnlock() {
        let directory = HomeNavigation(contacts: [.settings])
        var nav = directory
        XCTAssertTrue(nav.openUnlockedPhones(from: directory, split: false))
        XCTAssertEqual(nav.contacts, [.settings, .phones])
        nav = HomeNavigation()
        XCTAssertFalse(nav.openUnlockedPhones(from: directory, split: false))
        XCTAssertEqual(nav, HomeNavigation())

        let unfolded = HomeNavigation(detail: [.settings, .quietHours])
        nav = unfolded
        nav.openSetting(.linkAI, split: true)
        XCTAssertFalse(nav.openUnlockedPhones(from: unfolded, split: true))
        XCTAssertEqual(nav.detail, [.settings, .linkAI])
        let current = nav
        XCTAssertTrue(nav.openUnlockedPhones(from: current, split: true))
        XCTAssertEqual(nav.detail, [.settings, .phones])
    }

    /// Settings › Gateway › This Pixel goes over Settings, folded and unfolded.
    func testThisPixelOpensOverSettings() {
        var nav = HomeNavigation(contacts: [.settings])
        nav.push(.thisPixel, split: false)
        XCTAssertEqual(nav.contacts, [.settings, .thisPixel])
        XCTAssertEqual(nav.top(split: false), .thisPixel)
        nav = HomeNavigation(detail: [.settings])
        nav.push(.thisPixel, split: true)
        XCTAssertEqual(nav.detail, [.settings, .thisPixel])
    }

    /// This Pixel's sample is the contract's example; the Settings row's words come from it.
    func testThisPixelSamplesAndWords() throws {
        XCTAssertEqual(Samples.pixelManaged.revision, "0123456789abcdef")
        XCTAssertEqual(Samples.pixelManaged.report?.tempDeciC, 264)
        XCTAssertNil(Samples.settings.pixel, "Settings has no This Pixel row before Link answers")
        XCTAssertEqual(Samples.pixelSettings().pixel, PixelRowState(summary: "Changed on the Pixel", attention: true))
        XCTAssertEqual(Samples.pixelSettings(Samples.pixelApplied).pixel, PixelRowState(summary: "Silenced · Fewer screen wakes"))
        XCTAssertEqual(Samples.pixelSettings(Samples.pixelOff).pixel?.summary, "Off · the Pixel's own settings")
        XCTAssertEqual(
            Samples.pixelSettings(Samples.pixelNeedsConsent).pixel, PixelRowState(summary: "Needs your OK on the Pixel", attention: true)
        )
        // A change on its way shows at once.
        XCTAssertEqual(Samples.thisPixel(Samples.gatewayStatus(Samples.pixelApplied), pending: .set(.media, true)).shown?.media, true)
        XCTAssertEqual(Samples.thisPixel(Samples.gatewayStatus(Samples.pixelApplied), pending: .restore).shown?.anyOn, false)
        XCTAssertTrue(Samples.thisPixel(pending: .reapply).saving)
        XCTAssertTrue(Samples.thisPixel(ageS: 25).pixelFresh)
        XCTAssertFalse(Samples.thisPixel(ageS: 26).pixelFresh)
        XCTAssertFalse(Samples.thisPixel(stale: true).pixelFresh)
        XCTAssertEqual(Samples.pixelSettings(Samples.pixelPending).pixel?.summary, "Waiting for the Pixel")
        // Not paired: nothing to manage.
        XCTAssertNil(Samples.thisPixel(GatewayStatus(state: "empty")).shown)
    }

    /// Settings › Quiet hours goes over Settings; the keypad's chip opens it over Settings too.
    func testQuietHoursOpenOverSettings() {
        var nav = HomeNavigation(contacts: [.settings])
        nav.push(.quietHours, split: false)
        XCTAssertEqual(nav.contacts, [.settings, .quietHours])
        XCTAssertEqual(nav.top(split: false), .quietHours)
        nav = HomeNavigation(tab: .keypad)
        nav.show(.settings, split: false)
        nav.push(.quietHours, split: false)
        XCTAssertEqual(nav.tab, .contacts)
        XCTAssertEqual(nav.contacts, [.settings, .quietHours])
        nav = HomeNavigation(detail: [.person(Samples.sanne)])
        nav.show(.settings, split: true)
        nav.push(.quietHours, split: true)
        XCTAssertEqual(nav.detail, [.settings, .quietHours])
    }

    /// The unified Settings: folded, a directory link opens over the directory in place of the
    /// one opened before; unfolded, the directory takes the left pane and its page the right,
    /// and folding carries both across.
    func testSettingsDirectoryNavigation() {
        var nav = HomeNavigation(contacts: [.settings])
        nav.openSetting(.quietHours, split: false)
        XCTAssertEqual(nav.contacts, [.settings, .quietHours])
        XCTAssertFalse(nav.settingsDirectoryVisible(split: false))
        nav.push(.vocabulary, split: false)
        nav.openSetting(.settingsPage(.connection), split: false)
        XCTAssertEqual(nav.contacts, [.settings, .settingsPage(.connection)])
        nav = HomeNavigation(tab: .keypad)
        nav.openSetting(.quietHours, split: false)
        XCTAssertEqual(nav.tab, .contacts)
        XCTAssertEqual(nav.contacts, [.quietHours])
        XCTAssertTrue(HomeNavigation(contacts: [.settings]).settingsDirectoryVisible(split: false))

        nav = HomeNavigation(tab: .recents, list: .recents, detail: [.settings])
        XCTAssertTrue(nav.settingsOpen(split: true))
        XCTAssertFalse(nav.settingsOpen(split: false))
        XCTAssertTrue(nav.settingsDirectoryVisible(split: true))
        XCTAssertFalse(nav.recentsVisible(split: true), "the directory covers Recents' list")
        XCTAssertNil(nav.selectedSetting)
        nav.openSetting(.quietHours, split: true)
        XCTAssertEqual(nav.detail, [.settings, .quietHours])
        XCTAssertEqual(nav.selectedSetting, .quietHours)
        XCTAssertEqual(nav.top(split: true), .quietHours)
        XCTAssertTrue(nav.settingsDirectoryVisible(split: true), "still beside the page")
        nav.push(.vocabulary, split: true)
        XCTAssertEqual(nav.detail, [.settings, .quietHours, .vocabulary])
        nav.openSetting(.phones, split: true)
        XCTAssertEqual(nav.detail, [.settings, .phones])
        nav.fold(split: false)
        XCTAssertEqual(nav.tab, .recents)
        XCTAssertEqual(nav.recents, [.settings, .phones])
        nav.fold(split: true)
        XCTAssertEqual(nav.detail, [.settings, .phones])
        XCTAssertFalse(HomeNavigation(list: .recents, detail: [.status]).settingsOpen(split: true))
        XCTAssertTrue(HomeNavigation(list: .recents, detail: [.status]).recentsVisible(split: true))
        XCTAssertFalse(HomeNavigation(list: .messages, detail: [.settings]).messagesVisible(split: true))
    }

    /// Every directory link has its screen, and says who a change there reaches.
    func testSettingsRoutesAndScopes() {
        for page in SettingsPage.allCases {
            XCTAssertEqual(SettingsPage(route: HomeRoute(page)), page)
            XCTAssertEqual(HomeRoute(page).settingsScope, page.scope, page.title)
        }
        XCTAssertEqual(HomeRoute(.server), .status)
        XCTAssertEqual(HomeRoute(.whatsapp), .whatsappSettings)
        XCTAssertEqual(HomeRoute.vocabulary.settingsScope, .allPhones)
        XCTAssertEqual(HomeRoute.thisPixel.settingsScope, .pixel)
        XCTAssertNil(HomeRoute.settings.settingsScope)
        XCTAssertNil(HomeRoute.person(Samples.sanne).settingsScope)
        XCTAssertNil(SettingsPage(route: .vocabulary))
    }

    /// The directory's links and their values come from what Link has.
    func testSettingsDirectoryValues() {
        let s = Samples.settings
        XCTAssertEqual(s.pages(status: false), [.connection, .ringing, .app, .quietHours, .assistant, .transcripts, .linkAI, .phones, .pixel])
        XCTAssertTrue(s.pages(status: true).contains(.server))
        var full = Samples.pixelSettings(Samples.pixelApplied)
        full.whatsapp = WhatsAppRowState(.paused)
        XCTAssertEqual(full.pages(status: true), Set(SettingsPage.allCases))
        XCTAssertTrue(full.value(.whatsapp).attention)
        let older = SettingsUiState(
            deviceName: "iPhone Duo", deviceId: Samples.selfDeviceId, enrolledOn: "", serverHost: "10.42.0.40",
            reachable: true, pushRegistered: nil, sipLine: "", sipOk: nil, version: "0.1.0 (1)"
        )
        XCTAssertEqual(older.pages(status: false), [.connection, .ringing, .app], "an older Link: this phone's pages only")

        XCTAssertEqual(s.value(.connection).text, "Home network")
        XCTAssertEqual(s.value(.ringing).text, "Ready")
        XCTAssertEqual(s.value(.app).text, "0.1.0")
        XCTAssertEqual(s.value(.quietHours).text, "22:30–07:00")
        XCTAssertEqual(s.value(.assistant).text, "After 12\u{00A0}s")
        XCTAssertEqual(s.value(.transcripts).text, "On")
        XCTAssertEqual(s.value(.pixel).text, "Charges to 85%")
        XCTAssertEqual(s.value(.server).text, "Reachable")
        XCTAssertEqual(s.value(.phones).text, "")
        XCTAssertEqual(Samples.pixelSettings(Samples.pixelApplied).value(.pixel).text, "Silenced")
        XCTAssertEqual(Samples.pixelSettings().value(.pixel).text, "Needs a look")
        XCTAssertTrue(Samples.pixelSettings().value(.pixel).attention)

        var down = s
        down.reachable = false
        XCTAssertEqual(down.value(.connection).text, "Can't reach")
        XCTAssertTrue(down.value(.connection).attention)
        XCTAssertEqual(down.value(.server).text, "Can't reach")
        down.pinMismatch = true
        XCTAssertEqual(down.value(.connection).text, "Key changed")
        var alerts = s
        alerts.alertsRegistered = false
        XCTAssertEqual(alerts.value(.ringing).text, "Needs a look")
        var off = s
        off.receptionist?.receptionist.enabled = false
        off.transcripts?.transcripts.enabled = false
        XCTAssertEqual(off.value(.assistant).text, "Off")
        XCTAssertEqual(off.value(.transcripts).text, "Off")
    }

    /// Quiet hours' page: the card's line, the zone, and where calls go meanwhile.
    func testQuietHoursPageWords() throws {
        XCTAssertEqual(QuietHoursText.zone(try XCTUnwrap(TimeZone(identifier: "Europe/Amsterdam"))), "Amsterdam time")
        XCTAssertEqual(QuietHoursText.zone(try XCTUnwrap(TimeZone(identifier: "America/New_York"))), "New York time")
        XCTAssertEqual(QuietHoursText.cardStatus(.off, status: nil), "Off")
        XCTAssertEqual(QuietHoursText.cardStatus(.on, status: nil), "On until turned off")
        XCTAssertEqual(QuietHoursText.cardStatus(.scheduled, status: "On until 07:00"), "On until 07:00")
        XCTAssertEqual(
            QuietHoursText.whereCallsGo(favouritesRing: true, assistantAnswers: false),
            "Other calls go straight to voicemail. Texts still arrive."
        )
        XCTAssertEqual(
            QuietHoursText.whereCallsGo(favouritesRing: false, assistantAnswers: true),
            "All calls go straight to the assistant. Its messages wait in Recents without a notification. Texts still arrive."
        )
        let q = Samples.quietHours()
        XCTAssertEqual(q.zone, "Amsterdam time")
        XCTAssertEqual(q.assistantAnswers, false, "the sample's assistant is on, without quiet hours")
        XCTAssertEqual(q.favouritesRing, false)
        XCTAssertNil(QuietHoursUiState(shown: nil).assistantAnswers)
    }

    /// Unfolded, the pane bar's title is centred, and moves along past Back and Keypad
    /// (Quiet hours or Status over Settings) instead of running into them.
    func testThePaneBarTitleNeverCoversTheButtons() {
        let bar = CGRect(x: 16, y: 0, width: 420, height: 48)
        let gap = PaneBarLayout().spacing
        let centred = PaneBarLayout.title(in: bar, buttons: 110, title: 90, spacing: gap)
        XCTAssertEqual(centred.x, bar.midX - 45, "centred when it fits")
        XCTAssertEqual(centred.width, 90)
        let pushed = PaneBarLayout.title(in: bar, buttons: 166, title: 100, spacing: gap)
        XCTAssertEqual(pushed.x, 16 + 166 + gap, "just after Back and Keypad")
        XCTAssertEqual(pushed.width, 100)
        let long = PaneBarLayout.title(in: bar, buttons: 166, title: 400, spacing: gap)
        XCTAssertEqual(long.x, 16 + 166 + gap)
        XCTAssertEqual(long.width, 420 - 166 - gap, "cut short at the bar's end")
        XCTAssertEqual(PaneBarLayout.title(in: bar, buttons: 500, title: 90, spacing: gap).width, 0)
    }

    func testLicencesNameLinphoneAndItsLicence() {
        XCTAssertTrue(Licences.text.contains("Linphone SDK"))
        XCTAssertTrue(Licences.text.contains("GNU Affero General Public License v3"))
    }

    // MARK: Every screen lays out

    /// Builds every screen in a hosting controller, light and dark, at the outer screen's size.
    func testEveryScreenLaysOut() {
        let screens: [(String, AnyView)] = [
            ("welcome", AnyView(WelcomeScreen(deviceName: "iPhone Duo", error: LinkModel.unreachable))),
            ("confirm enroll", AnyView(ConfirmEnrollLinkSheet(host: "10.42.0.40", pinPrefix: "q3Vx Tz8L Ka2M"))),
            ("enter code", AnyView(NavigationStack { EnterCodeScreen(state: Samples.enterCode) })),
            ("permissions", AnyView(PermissionsScreen(state: Samples.permissions))),
            ("permissions limited", AnyView(PermissionsScreen(state: PermissionsUiState(
                permissions: LinkPermissions(microphone: .granted, notifications: .denied, contacts: .limited)
            )))),
            ("signed out", AnyView(SignedOutScreen())),
            ("locked", AnyView(LockedScreen())),
            ("keypad", AnyView(KeypadScreen(state: KeypadState(input: "112", status: .paused, permissionsMissing: true)))),
            ("keypad contact", AnyView(KeypadScreen(state: KeypadState(input: "0612345678", contact: ContactMatch(name: "Sanne Visser", label: "Mobile"))))),
            ("keypad pin mismatch", AnyView(KeypadScreen(state: KeypadState(input: "", status: .pinMismatch)))),
            ("keypad quiet hours", AnyView(KeypadScreen(state: KeypadState(input: "", status: .offline, quietHours: true)))),
            ("quiet hours", AnyView(NavigationStack { QuietHoursScreen(state: Samples.quietHours()) })),
            ("quiet hours waiting", AnyView(NavigationStack { QuietHoursScreen(state: Samples.quietHours(active: false)) })),
            ("quiet hours on", AnyView(NavigationStack { QuietHoursScreen(state: Samples.quietHours(.on)) })),
            ("quiet hours off", AnyView(NavigationStack { QuietHoursScreen(state: Samples.quietHours(.off)) })),
            ("quiet hours saving", AnyView(NavigationStack { QuietHoursScreen(state: Samples.quietHours(.scheduled, saving: .from("23:00"))) })),
            ("quiet hours error", AnyView(NavigationStack {
                QuietHoursScreen(state: Samples.quietHours(.on, error: SettingsModel.changedElsewhere))
            })),
            ("quiet hours older link", AnyView(NavigationStack { QuietHoursScreen(state: QuietHoursUiState(shown: nil, notFound: true)) })),
            ("quiet hours unreachable", AnyView(NavigationStack { QuietHoursScreen(state: QuietHoursUiState(shown: nil, error: SettingsModel.unreachable)) })),
            ("quiet hours paused", AnyView(NavigationStack { QuietHoursScreen(state: QuietHoursUiState(shown: nil, error: SettingsModel.paused)) })),
            ("quiet hours loading", AnyView(NavigationStack { QuietHoursScreen(state: QuietHoursUiState(shown: nil)) })),
            ("quiet hours time", AnyView(QuietHoursTimeSheet(title: "From", time: "22:30"))),
            ("quiet hours time refused", AnyView(QuietHoursTimeSheet(title: "Until", time: "22:30", error: SettingsRules.sameTimes))),
            ("recents quiet hours", AnyView(NavigationStack { RecentsScreen(state: Samples.recents(names: Samples.contacts, quietHours: true)) })),
            ("recents names", AnyView(NavigationStack { RecentsScreen(state: Samples.recents(expandedId: "a2", names: Samples.contacts)) })),
            ("recents", AnyView(NavigationStack { RecentsScreen(state: Samples.recents(expandedId: "a2", offline: true)) })),
            ("recents loading", AnyView(NavigationStack { RecentsScreen(state: RecentsUiState(loading: true)) })),
            ("recents empty", AnyView(NavigationStack { RecentsScreen(state: RecentsUiState(missedOnly: true)) })),
            ("settings", AnyView(NavigationStack { SettingsScreen(state: Samples.settings) })),
            ("settings this pixel", AnyView(NavigationStack { SettingsScreen(state: Samples.pixelSettings()) })),
            ("settings search", AnyView(NavigationStack { SettingsScreen(state: Samples.pixelSettings(), onStatus: {}, query: "battery") })),
            ("settings search nothing", AnyView(NavigationStack { SettingsScreen(state: Samples.settings, query: "zzz") })),
            ("settings selected", AnyView(NavigationStack { SettingsScreen(state: Samples.settings, selected: .quietHours) })),
            ("settings page connection", AnyView(NavigationStack { SettingsPageScreen(page: .connection, state: Samples.settings) })),
            ("settings page ringing", AnyView(NavigationStack { SettingsPageScreen(page: .ringing, state: Samples.settings) })),
            ("settings page app", AnyView(NavigationStack { SettingsPageScreen(page: .app, state: {
                var s = Samples.settings
                s.whatsappReplies = true
                return s
            }()) })),
            ("settings page assistant", AnyView(NavigationStack { SettingsPageScreen(page: .assistant, state: Samples.spamSettings()) })),
            ("settings page transcripts", AnyView(NavigationStack { SettingsPageScreen(page: .transcripts, state: Samples.settings) })),
            ("settings page pixel", AnyView(NavigationStack { SettingsPageScreen(page: .pixel, state: Samples.pixelSettings()) })),
            ("settings page pixel without a pixel", AnyView(NavigationStack { SettingsPageScreen(page: .pixel, state: Samples.settings) })),
            ("quiet hours off", AnyView(NavigationStack { QuietHoursScreen(state: Samples.quietHours(.off)) })),
            ("quiet hours on saving", AnyView(NavigationStack { QuietHoursScreen(state: Samples.quietHours(.on, saving: .mode(.scheduled))) })),
            ("this pixel", AnyView(NavigationStack { ThisPixelScreen(state: Samples.thisPixel()) })),
            ("this pixel applied", AnyView(NavigationStack { ThisPixelScreen(state: Samples.thisPixel(Samples.gatewayStatus(Samples.pixelApplied))) })),
            ("this pixel pending", AnyView(NavigationStack { ThisPixelScreen(state: Samples.thisPixel(Samples.gatewayStatus(Samples.pixelPending))) })),
            ("this pixel consent", AnyView(NavigationStack { ThisPixelScreen(state: Samples.thisPixel(Samples.gatewayStatus(Samples.pixelNeedsConsent))) })),
            ("this pixel unavailable", AnyView(NavigationStack {
                ThisPixelScreen(state: Samples.thisPixel(Samples.gatewayStatus(Samples.pixelUnavailable)))
            })),
            ("this pixel off", AnyView(NavigationStack { ThisPixelScreen(state: Samples.thisPixel(Samples.gatewayStatus(Samples.pixelOff))) })),
            ("this pixel offline", AnyView(NavigationStack {
                ThisPixelScreen(state: Samples.thisPixel(Samples.gatewayStatus(PixelManagement(revision: "0123456789abcdef", silent: true), fresh: false)))
            })),
            ("this pixel stale saving error", AnyView(NavigationStack {
                ThisPixelScreen(state: Samples.thisPixel(pending: .reapply, error: PixelModel.changedElsewhere, stale: true, ageS: 80))
            })),
            ("this pixel not paired", AnyView(NavigationStack { ThisPixelScreen(state: Samples.thisPixel(GatewayStatus(state: "empty"))) })),
            ("this pixel older link", AnyView(NavigationStack { ThisPixelScreen(state: Samples.thisPixel(nil, notFound: true)) })),
            ("this pixel unreachable", AnyView(NavigationStack { ThisPixelScreen(state: Samples.thisPixel(nil, unreachable: true)) })),
            ("this pixel loading", AnyView(NavigationStack { ThisPixelScreen(state: Samples.thisPixel(nil)) })),
            ("settings transcripts off saving", AnyView(NavigationStack { SettingsScreen(state: {
                var s = Samples.settings
                s.transcripts = TranscriptsUiState(transcripts: Transcripts(enabled: false), saving: true, sending: true, error: SettingsModel.changedElsewhere)
                return s
            }()) })),
            ("transcript", AnyView(NavigationStack { TranscriptScreen(state: Samples.transcriptState()) })),
            ("transcript refreshing", AnyView(NavigationStack { TranscriptScreen(state: Samples.transcriptState(refreshing: true)) })),
            ("transcript silent", AnyView(NavigationStack { TranscriptScreen(state: Samples.transcriptState(silent: true)) })),
            ("transcript loading", AnyView(NavigationStack { TranscriptScreen(state: Samples.transcriptState(.loading)) })),
            ("transcript pending", AnyView(NavigationStack { TranscriptScreen(state: Samples.transcriptState(.pending)) })),
            ("transcript failed", AnyView(NavigationStack { TranscriptScreen(state: Samples.transcriptState(.failed)) })),
            ("transcript not found", AnyView(NavigationStack { TranscriptScreen(state: Samples.transcriptState(.notFound)) })),
            ("transcript unreachable", AnyView(NavigationStack { TranscriptScreen(state: Samples.transcriptState(.unreachable)) })),
            ("transcript paused", AnyView(NavigationStack { TranscriptScreen(state: Samples.transcriptState(.paused)) })),
            ("transcript editable", AnyView(NavigationStack { TranscriptScreen(state: Samples.transcriptState(editable: true)) })),
            ("transcript summary updating", AnyView(NavigationStack { TranscriptScreen(state: Samples.transcriptState(updating: true)) })),
            ("correct transcript", AnyView(TranscriptEditSheet(turn: Samples.editTurn, remember: true))),
            ("vocabulary", AnyView(NavigationStack { VocabularyScreen(state: Samples.vocabulary) })),
            ("vocabulary empty", AnyView(NavigationStack { VocabularyScreen(state: VocabularyUiState()) })),
            ("vocabulary loading", AnyView(NavigationStack { VocabularyScreen(state: VocabularyUiState(editable: false, loading: true)) })),
            ("vocabulary older link", AnyView(NavigationStack { VocabularyScreen(state: VocabularyUiState(editable: false, notFound: true)) })),
            ("recents transcript", AnyView(NavigationStack { RecentsScreen(state: Samples.recents(expandedId: "a3", names: Samples.contacts)) })),
            ("recents assistant", AnyView(NavigationStack {
                RecentsScreen(state: Samples.recents(expandedId: "r1", names: Samples.contacts, assistant: true, assistantCall: Samples.assistantCall))
            })),
            ("recents assistant numbers", AnyView(NavigationStack { RecentsScreen(state: Samples.recents(expandedId: "r3", assistant: true)) })),
            ("settings assistant off saving", AnyView(NavigationStack { SettingsScreen(state: {
                var s = Samples.settings
                s.receptionist = ReceptionistUiState(
                    receptionist: ReceptionistRules.defaultReceptionist, saving: true, sending: true, error: SettingsModel.changedElsewhere
                )
                return s
            }()) })),
            ("assistant message", AnyView(NavigationStack { TranscriptScreen(state: Samples.assistantDetailState()) })),
            ("assistant message loading", AnyView(NavigationStack { TranscriptScreen(state: Samples.assistantDetailState(.loading)) })),
            ("assistant message unreachable", AnyView(NavigationStack { TranscriptScreen(state: Samples.assistantDetailState(.unreachable)) })),
            ("assistant no message", AnyView(NavigationStack { TranscriptScreen(state: Samples.assistantDetailState(entryId: "r3")) })),
            ("assistant failed", AnyView(NavigationStack { TranscriptScreen(state: Samples.assistantDetailState(entryId: "r4")) })),
            ("settings pin mismatch", AnyView(NavigationStack { SettingsScreen(state: SettingsUiState(
                deviceName: "iPhone Duo", deviceId: Samples.selfDeviceId, enrolledOn: "", serverHost: "10.42.0.40",
                reachable: false, pushRegistered: true, sipLine: "SIP account not checked yet", sipOk: nil,
                pinMismatch: true, version: "0.1.0 (1)"
            )) })),
            ("sign out", AnyView(SignOutSheet(busy: true))),
            ("offline sign out", AnyView(OfflineSignOutSheet(deviceId: Samples.selfDeviceId))),
            ("licences", AnyView(LicencesSheet())),
            ("settings tailscale", AnyView(NavigationStack { SettingsScreen(state: SettingsUiState(
                deviceName: "iPhone Duo", deviceId: Samples.selfDeviceId, enrolledOn: "10 Dec 2026", serverHost: "100.101.102.103",
                serverKind: "Tailscale", reachable: true, pushRegistered: true, sipLine: "SIP account checked at 21:02", sipOk: true,
                version: "0.1.0 (1)"
            )) })),
            ("server address", AnyView(ServerAddressSheet(state: AddressChangeState()))),
            ("server address previous", AnyView(ServerAddressSheet(state: Samples.addressEdit))),
            ("server address checking", AnyView(ServerAddressSheet(state: AddressChangeState(step: .checking, input: "100.101.102.103")))),
            ("server address error", AnyView(ServerAddressSheet(state: AddressChangeState(
                input: "100.101.102.103", error: AddressText.unreachable, previous: "10.42.0.66"
            )))),
            ("server address confirm", AnyView(ServerAddressSheet(state: Samples.addressConfirm))),
            ("server address switching", AnyView(ServerAddressSheet(state: {
                var s = Samples.addressConfirm
                s.step = .saving
                return s
            }()))),
            ("incoming", AnyView(CallScreen(call: Samples.ringing, now: Samples.now))),
            ("incoming contact", AnyView(CallScreen(call: Samples.ringingContact, now: Samples.now))),
            ("incoming screened", AnyView(CallScreen(call: Samples.ringingScreened, now: Samples.now))),
            ("incoming screened waiting", AnyView(CallScreen(call: CallUi(
                callId: "s", direction: .inbound, phase: .ringing, number: "+31612345678", numberLoaded: true, screened: true
            ), now: Samples.now))),
            ("assistant answered", AnyView(CallScreen(call: Samples.assistantAnswered, now: Samples.now))),
            ("missed unknown number", AnyView(CallScreen(call: CallUi(
                callId: "m", direction: .inbound, phase: .ended, numberLoaded: true, end: CallEnd("Missed call", "the caller hung up", missed: true)
            ), now: Samples.now))),
            ("in call", AnyView(CallScreen(call: Samples.connected, now: Samples.now))),
            ("in call waiting for audio", AnyView(CallScreen(call: Samples.connectedAudioPending, now: Samples.now))),
            ("in call transcribe locked", AnyView(CallScreen(call: Samples.connected, now: Samples.now, transcribe: .locked))),
            ("picking up transcribe off", AnyView(CallScreen(call: Samples.pickingUp, now: Samples.now, transcribe: .off))),
            ("pick-up back", AnyView(CallScreen(call: Samples.pickupBack, now: Samples.now))),
            ("incoming transcribe", AnyView(CallScreen(call: Samples.ringing, now: Samples.now, transcribe: .on, declineToAssistant: true))),
            ("calling transcribe not off", AnyView(CallScreen(call: Samples.callingTranscribeNotOff, now: Samples.now, transcribe: .on))),
            ("assistant call older link", AnyView(NavigationStack {
                AssistantCallScreen(state: Samples.liveCall(turns: 0, transcriptMissing: true, pickUpOffered: false))
            })),
            ("incoming decline to assistant", AnyView(CallScreen(call: Samples.ringing, now: Samples.now, declineToAssistant: true))),
            ("sent to the assistant", AnyView(CallScreen(call: Samples.sentToAssistant, now: Samples.now))),
            ("assistant call", AnyView(NavigationStack { AssistantCallScreen(state: Samples.liveCall()) })),
            ("assistant call connecting", AnyView(NavigationStack { AssistantCallScreen(state: Samples.liveCall(.connecting, turns: 0)) })),
            ("assistant call loading", AnyView(NavigationStack { AssistantCallScreen(state: AssistantCallUiState(who: ReceptionistRules.caller, phase: .loading)) })),
            ("assistant call unreachable", AnyView(NavigationStack { AssistantCallScreen(state: Samples.liveCall(.unreachable, turns: 0)) })),
            ("assistant call no transcript", AnyView(NavigationStack { AssistantCallScreen(state: Samples.liveCall(turns: 0, transcriptMissing: true)) })),
            ("assistant call busy", AnyView(NavigationStack {
                AssistantCallScreen(state: Samples.liveCall(canPickUp: false, pickupError: "Another call is using the line."))
            })),
            ("assistant call put through", AnyView(NavigationStack { AssistantCallScreen(state: Samples.liveCall(.screening)) })),
            ("assistant call picked up elsewhere", AnyView(NavigationStack { AssistantCallScreen(state: Samples.liveCall(.pickedUpElsewhere)) })),
            ("spam assistant call", AnyView(NavigationStack { AssistantCallScreen(state: Samples.spamLiveCall()) })),
            ("spam incoming", AnyView(CallScreen(call: Samples.ringingSpam, now: Samples.now, declineToAssistant: true))),
            ("spam assistant answered", AnyView(CallScreen(call: Samples.spamAssistantAnswered, now: Samples.now))),
            ("spam recents", AnyView(NavigationStack {
                RecentsScreen(state: Samples.recents(expandedId: "s2", names: Samples.contacts, assistantCall: Samples.spamAssistantCall, spam: true))
            })),
            ("spam settings", AnyView(NavigationStack { SettingsScreen(state: Samples.spamSettings()) })),
            ("keypad transcribe", AnyView(KeypadScreen(state: KeypadState(input: "0201234567", quietHours: true, transcribe: false)))),
            ("home assistant call", AnyView(Self.home(HomeNavigation(tab: .recents, recents: [.assistantCall("r9")], list: .recents, detail: [.assistantCall("r9")])))),
            ("tone pad", AnyView(CallScreen(call: Samples.connected, now: Samples.now, keypadOpen: true))),
            ("messages", AnyView(NavigationStack { MessagesScreen(state: Samples.messages(banner: SMSRules.serverUnreachable)) })),
            ("messages loading", AnyView(NavigationStack { MessagesScreen(state: MessagesUiState(loading: true)) })),
            ("messages empty", AnyView(NavigationStack { MessagesScreen(state: MessagesUiState()) })),
            ("messages delete conversation", AnyView(NavigationStack {
                MessagesScreen(state: Samples.messages(names: Samples.contacts), confirmingPeer: Samples.smsPeer)
            })),
            ("conversation", AnyView(NavigationStack { ConversationScreen(state: Samples.conversation(draft: String(repeating: "x", count: 74))) })),
            ("conversation off", AnyView(NavigationStack {
                ConversationScreen(state: Samples.conversation(composerOn: false, banner: SMSRules.banner(.unconfigured, offline: false)))
            })),
            ("conversation blocked", AnyView(NavigationStack { ConversationScreen(state: Samples.conversation(peer: "Odido")) })),
            ("conversation contact", AnyView(NavigationStack { ConversationScreen(state: Samples.conversation(names: Samples.contacts)) })),
            ("messages names", AnyView(NavigationStack { MessagesScreen(state: Samples.messages(names: Samples.contacts)) })),
            ("new message contact", AnyView(NavigationStack {
                NewMessageScreen(state: NewMessageUiState(to: "0612345678", toContact: ContactMatch(name: "Sanne Visser", label: "Mobile")))
            })),
            ("new message", AnyView(NavigationStack { NewMessageScreen(state: NewMessageUiState(to: "0900 1234", draft: "Hi 😀")) })),
            ("messages placeholder", AnyView(MessagesPlaceholder())),
            ("whatsapp lane", AnyView(NavigationStack { MessagesScreen(state: Samples.whatsappMessages()) })),
            ("whatsapp lane texts", AnyView(NavigationStack { MessagesScreen(state: Samples.whatsappMessages(lane: .texts)) })),
            ("whatsapp lane not linked", AnyView(NavigationStack { MessagesScreen(state: Samples.whatsappMessages(state: "unlinked")) })),
            ("whatsapp lane paused", AnyView(NavigationStack { MessagesScreen(state: Samples.whatsappMessages(state: "paused")) })),
            ("whatsapp lane paused away", AnyView(NavigationStack {
                MessagesScreen(state: Samples.whatsappMessages(state: "paused", resumeNote: PhonesRules.homeOnly))
            })),
            ("whatsapp lane unavailable", AnyView(NavigationStack { MessagesScreen(state: Samples.whatsappMessages(state: "unavailable", kept: true)) })),
            ("whatsapp lane unavailable empty", AnyView(NavigationStack { MessagesScreen(state: Samples.whatsappMessages(state: "unavailable")) })),
            ("whatsapp search", AnyView(NavigationStack { MessagesScreen(state: Samples.whatsappMessages(query: "an")) })),
            ("whatsapp chat", AnyView(NavigationStack { WhatsAppChatScreen(state: Samples.whatsappChat(typing: true)) })),
            ("whatsapp chat offline", AnyView(NavigationStack {
                WhatsAppChatScreen(state: Samples.whatsappChat(state: "disconnected", draft: "Which side?", pending: [Samples.whatsappUnsure]))
            })),
            ("whatsapp chat paused away", AnyView(NavigationStack {
                WhatsAppChatScreen(state: Samples.whatsappChat(state: "paused", draft: "Which side?", resumeNote: PhonesRules.homeOnly))
            })),
            ("whatsapp chat unavailable", AnyView(NavigationStack { WhatsAppChatScreen(state: Samples.whatsappChat(state: "unavailable", draft: "Hi")) })),
            ("whatsapp group", AnyView(NavigationStack { WhatsAppChatScreen(state: Samples.whatsappGroup()) })),
            ("whatsapp texts", AnyView(NavigationStack { ConversationScreen(state: Samples.whatsappTexts(moved: true)) })),
            ("whatsapp new", AnyView(NavigationStack { WhatsAppNewScreen(state: Samples.whatsappNew()) })),
            ("whatsapp new not on whatsapp", AnyView(NavigationStack { WhatsAppNewScreen(state: Samples.whatsappNew(lookup: .notOnWhatsApp)) })),
            ("whatsapp settings", AnyView(NavigationStack { WhatsAppSettingsScreen(state: Samples.whatsappSettings()) })),
            ("whatsapp settings paused", AnyView(NavigationStack {
                WhatsAppSettingsScreen(state: Samples.whatsappSettings("paused"))
            })),
            ("whatsapp settings not linked", AnyView(NavigationStack {
                WhatsAppSettingsScreen(state: Samples.whatsappSettings("unlinked"))
            })),
            ("whatsapp settings unavailable", AnyView(NavigationStack { WhatsAppSettingsScreen(state: Samples.whatsappSettings("unavailable")) })),
            ("whatsapp settings another account", AnyView(NavigationStack {
                WhatsAppSettingsScreen(state: Samples.whatsappSettings("account_mismatch", mismatchHeld: true))
            })),
            ("whatsapp new unavailable", AnyView(NavigationStack { WhatsAppNewScreen(state: Samples.whatsappNew(lookup: nil, state: "unavailable")) })),
            ("whatsapp settings linking hidden", AnyView(NavigationStack {
                WhatsAppSettingsScreen(
                    state: Samples.whatsappSettings("linking", linking: true, code: Samples.dummyLinkCode),
                    hidden: true
                )
            })),
            ("home whatsapp chat", AnyView(Self.home(HomeNavigation(tab: .messages, messages: [.whatsappChat(Samples.waAnna)], list: .messages, detail: [.whatsappChat(Samples.waAnna)])))),
            ("home messages", AnyView(Self.home(HomeNavigation(tab: .messages, list: .messages, detail: [.conversation(Samples.smsPeer)])))),
            ("home contacts", AnyView(Self.home(HomeNavigation()))),
            ("home person", AnyView(Self.home(HomeNavigation(contacts: [.person(Samples.sanne)], detail: [.person(Samples.sanne)])))),
            ("home keypad", AnyView(Self.home(HomeNavigation(tab: .keypad, list: .recents)))),
            ("home settings", AnyView(Self.home(HomeNavigation(recents: [.settings], detail: [.settings])))),
            ("home status", AnyView(Self.home(HomeNavigation(contacts: [.settings, .status], detail: [.settings, .status])))),
            ("home quiet hours", AnyView(Self.home(HomeNavigation(contacts: [.settings, .quietHours], detail: [.settings, .quietHours])))),
            ("home phones", AnyView(Self.home(HomeNavigation(contacts: [.settings, .phones], detail: [.settings, .phones])))),
            ("home settings page", AnyView(Self.home(HomeNavigation(
                contacts: [.settings, .settingsPage(.pixel), .thisPixel], detail: [.settings, .settingsPage(.pixel), .thisPixel]
            )))),
            ("phones", AnyView(NavigationStack { PhonesScreen(state: Samples.phones()) })),
            ("phones locked", AnyView(NavigationStack { PhonesScreen(state: Samples.phones(unlocked: false)) })),
            ("phones no screen lock", AnyView(NavigationStack {
                PhonesScreen(state: Samples.phones(unlocked: false, lockMessage: PhonesRules.setScreenLock))
            })),
            ("phones checking", AnyView(NavigationStack { PhonesScreen(state: Samples.phones(unlocked: false, checking: true)) })),
            ("phones error", AnyView(NavigationStack { PhonesScreen(state: Samples.phones(error: PhonesRules.thisPhone)) })),
            ("phones older link", AnyView(NavigationStack { PhonesScreen(state: Samples.phones(notFound: true)) })),
            ("phones loading", AnyView(NavigationStack { PhonesScreen(state: PhonesUiState(unlocked: true)) })),
            ("phones unreachable", AnyView(NavigationStack { PhonesScreen(state: PhonesUiState(unlocked: true, loadError: PhonesRules.unreachable)) })),
            ("phones pin set", AnyView(NavigationStack { PhonesScreen(state: Samples.phones(pin: .set)) })),
            ("phones pin away", AnyView(NavigationStack { PhonesScreen(state: Samples.phones(pin: .homeOnly)) })),
            ("pin change", AnyView(PinChangeSheet(state: PinChangeState(step: .current, changing: true, digits: 3)))),
            ("pin change refused", AnyView(PinChangeSheet(state: PinChangeState(step: .new, changing: false, error: PairingText.homeOnly)))),
            ("pin saved", AnyView(PinChangeSheet(state: PinChangeState(step: .done, changing: false)))),
            ("connect at home searching", AnyView(NavigationStack { PairScreen(state: Samples.pair(.searching)) })),
            ("connect at home not found", AnyView(NavigationStack { PairScreen(state: Samples.pair(.notFound, error: PairingText.notYours)) })),
            ("connect at home older", AnyView(NavigationStack { PairScreen(state: Samples.pair(.older)) })),
            ("connect at home found", AnyView(NavigationStack { PairScreen(state: Samples.pair(.found)) })),
            ("connect at home compare", AnyView(NavigationStack { PairScreen(state: Samples.pair(.found, key: Samples.otherKey)) })),
            ("connect at home locked", AnyView(NavigationStack { PairScreen(state: Samples.pair(.locked)) })),
            ("connect at home pin", AnyView(NavigationStack { PairScreen(state: Samples.pair(.confirm, digits: 4, error: PairingText.noMatch)) })),
            ("connect at home joining", AnyView(NavigationStack { PairScreen(state: Samples.pair(.enter, digits: 6, sending: true)) })),
            ("phone", AnyView(PhoneSheet(phone: Samples.phones().phones![0]))),
            ("phone this one", AnyView(PhoneSheet(phone: Samples.phones().phones![1]))),
            ("phone disabled", AnyView(PhoneSheet(phone: Samples.phones().phones![2], busy: true))),
            ("phone remove", AnyView(PhoneSheet(phone: Samples.phones().phones![0], confirming: true))),
            ("add phone", AnyView(AddPhoneSheet(name: "Work iPhone"))),
            ("add phone away", AnyView(AddPhoneSheet(error: PhonesRules.homeOnly, name: "Work iPhone"))),
            ("add phone code", AnyView(AddPhoneSheet(code: Samples.phones(code: true).code, now: Samples.phonesNow))),
            ("add phone code hidden", AnyView(AddPhoneSheet(code: Samples.phones(code: true).code, hidden: true, now: Samples.phonesNow))),
            ("add phone code ran out", AnyView(AddPhoneSheet(code: Samples.phones(code: true).code, now: Samples.phones(code: true).code!.expiresAt))),
            ("settings battery off", AnyView(NavigationStack { SettingsScreen(state: {
                var s = Samples.settings
                s.batteryCare = BatteryCareUiState(care: BatteryCare(enabled: false, limitPercent: 80), error: SettingsModel.changeRefused)
                s.phones = PhonesRowState(message: PhonesRules.setScreenLock)
                return s
            }()) })),
            ("status", AnyView(NavigationStack { StatusScreen(state: Samples.statusState()) })),
            ("status no service", AnyView(NavigationStack { StatusScreen(state: Samples.statusState(Samples.statusNoService)) })),
            ("status no gateway", AnyView(NavigationStack { StatusScreen(state: Samples.statusState(Samples.statusNoGateway)) })),
            ("status not current", AnyView(NavigationStack { StatusScreen(state: Samples.statusState(ageS: 140, stale: true)) })),
            ("status older link", AnyView(NavigationStack { StatusScreen(state: Samples.statusState(nil, notFound: true)) })),
            ("status unreachable", AnyView(NavigationStack { StatusScreen(state: Samples.statusState(nil, unreachable: true)) })),
            ("status loading", AnyView(NavigationStack { StatusScreen(state: Samples.statusState(nil)) })),
            ("contacts", AnyView(NavigationStack { ContactsScreen(state: Samples.contactsState()) })),
            ("contacts offline", AnyView(NavigationStack { ContactsScreen(state: Samples.contactsState(line: .offline, editable: false, offline: true)) })),
            ("contacts paused", AnyView(NavigationStack { ContactsScreen(state: Samples.contactsState(line: .paused)) })),
            ("contacts ask", AnyView(NavigationStack { ContactsScreen(state: Samples.contactsState(access: .ask)) })),
            ("contacts later", AnyView(NavigationStack { ContactsScreen(state: Samples.contactsState(access: .later)) })),
            ("contacts limited", AnyView(NavigationStack { ContactsScreen(state: Samples.contactsState(access: .limited)) })),
            ("contacts loading", AnyView(NavigationStack { ContactsScreen(state: Samples.contactsState(loading: true, favourites: [])) })),
            ("contacts empty", AnyView(NavigationStack { ContactsScreen(state: Samples.contactsState(favourites: [], people: .none)) })),
            ("contacts search", AnyView(NavigationStack { ContactsScreen(state: Samples.contactsState(query: "an")) })),
            ("contacts no results", AnyView(NavigationStack { ContactsScreen(state: Samples.contactsState(query: "xyz")) })),
            ("edit favourites", AnyView(NavigationStack { EditFavouritesScreen(state: Samples.editFavourites()) })),
            ("edit favourites offline", AnyView(NavigationStack { EditFavouritesScreen(state: Samples.editFavourites(editable: false)) })),
            ("add favourite", AnyView(NavigationStack { AddFavouriteScreen(state: Samples.addFavourite) })),
            ("add favourite empty", AnyView(NavigationStack { AddFavouriteScreen(state: AddFavouriteUiState(query: "0699")) })),
            ("person", AnyView(NavigationStack { PersonScreen(state: Samples.person(Samples.sanne)) })),
            ("person number", AnyView(NavigationStack { PersonScreen(state: Samples.person(Samples.stranger)) })),
            ("person not callable", AnyView(NavigationStack { PersonScreen(state: Samples.person(Samples.tom)) })),
            ("person error", AnyView(NavigationStack {
                PersonScreen(state: PersonUiState(info: Samples.person(Samples.sanne).info, favouritesEditable: false, favouriteError: FavouritesModel.unreachable))
            })),
            ("person history", AnyView(NavigationStack { PersonHistoryScreen(title: "Sanne Visser", items: Samples.person(Samples.sanne).info.timeline) })),
            ("person gone", AnyView(PersonGoneScreen())),
            ("keypad empty", AnyView(KeypadScreen(state: KeypadState()))),
            ("keypad suggestions", AnyView(KeypadScreen(state: Samples.keypadSuggesting))),
            ("keypad whole number", AnyView(KeypadScreen(state: Samples.keypad(input: "0698765432")))),
            ("recents folded open", AnyView(NavigationStack { RecentsScreen(state: Samples.recents(expandedId: "b1", names: Samples.contacts)) })),
            ("recents search", AnyView(NavigationStack { RecentsScreen(state: Samples.recents(names: Samples.contacts, query: "anna")) })),
            ("recents line", AnyView(NavigationStack { RecentsScreen(state: Samples.recents(offline: true, line: .offline)) })),
            ("messages line", AnyView(NavigationStack { MessagesScreen(state: Samples.messages(names: Samples.contacts, line: .pushNotSetUp)) })),
            ("new message suggestions", AnyView(NavigationStack { NewMessageScreen(state: Samples.newMessageSuggesting) })),
            ("whatsapp photos", AnyView(NavigationStack {
                WhatsAppChatScreen(state: Samples.whatsappChat(suggestions: Samples.whatsappSuggestions, photos: true))
            })),
            ("whatsapp send photos", AnyView(WhatsAppSendPhotosSheet(to: "Anna de Vries", drafts: Samples.whatsappPicked))),
            ("whatsapp photo viewer", AnyView(WhatsAppPhotoViewer(photo: WhatsAppBubblePhoto(id: "x", state: .ready(Samples.sampleCanalPhoto))))),
        ]
        for (name, view) in screens {
            for style in [UIUserInterfaceStyle.light, .dark] {
                for split in [false, true] {
                    // Release each rendered screen before building the next one.
                    autoreleasepool {
                        let rect = split ? CGRect(x: 0, y: 0, width: 951, height: 669) : CGRect(x: 0, y: 0, width: 466, height: 678)
                        let host = UIHostingController(rootView: view.environment(\.foldSplit, split))
                        let window = UIWindow(frame: rect)
                        window.overrideUserInterfaceStyle = style
                        window.rootViewController = host
                        window.isHidden = false
                        host.view.layoutIfNeeded()
                        RunLoop.main.run(until: Date().addingTimeInterval(0.02))
                        let image = UIGraphicsImageRenderer(bounds: rect).image { window.layer.render(in: $0.cgContext) }
                        XCTAssertGreaterThan(Self.colours(image), 2, "\(name) (\(style == .dark ? "dark" : "light"), \(split ? "unfolded" : "folded")) drew nothing")
                        window.isHidden = true
                        window.rootViewController = nil
                    }
                }
            }
        }
    }

    /// The home with sample screens, as the root builds it.
    static func home(_ nav: HomeNavigation) -> some View {
        HomeScreen(nav: .constant(nav), unseenMissed: 1, unreadMessages: 2, signal: Samples.bars()) {
            ContactsScreen(state: Samples.contactsState())
        } recents: {
            RecentsScreen(state: Samples.recents(names: Samples.contacts))
        } keypad: {
            KeypadScreen(state: Samples.keypad)
        } messages: {
            MessagesScreen(state: Samples.messages(names: Samples.contacts))
        } destination: { route in
            switch route {
            case .person(let ref): PersonScreen(state: Samples.person(ref))
            case .history(let ref): PersonHistoryScreen(title: "Calls and texts", items: Samples.person(ref).info.timeline)
            case .conversation(let peer): ConversationScreen(state: Samples.conversation(peer: peer, names: Samples.contacts))
            case .newMessage: NewMessageScreen(state: Samples.newMessage)
            case .settings: SettingsScreen(state: Samples.settings, onStatus: {})
            case .status: StatusScreen(state: Samples.statusState())
            case .quietHours: QuietHoursScreen(state: Samples.quietHours())
            case .phones: PhonesScreen(state: Samples.phones())
            case .vocabulary: VocabularyScreen(state: Samples.vocabulary)
            case .thisPixel: ThisPixelScreen(state: Samples.thisPixel())
            case .linkAI: LinkAIScreen(state: Samples.linkAI())
            case .transcript: TranscriptScreen(state: Samples.transcriptState())
            case .assistantCall: AssistantCallScreen(state: Samples.liveCall())
            case .whatsappChat: WhatsAppChatScreen(state: Samples.whatsappChat())
            case .whatsappNew: WhatsAppNewScreen(state: Samples.whatsappNew())
            case .whatsappSettings: WhatsAppSettingsScreen(state: Samples.whatsappSettings())
            case .settingsPage(let page): SettingsPageScreen(page: page, state: Samples.settings)
            }
        }
    }

    /// How many different colours a grid of points across the image has.
    static func colours(_ image: UIImage) -> Int {
        guard let cg = image.cgImage, let data = cg.dataProvider?.data, let bytes = CFDataGetBytePtr(data) else { return 0 }
        var seen = Set<UInt32>()
        let step = max(1, min(cg.width, cg.height) / 60)
        for y in stride(from: 0, to: cg.height, by: step) {
            for x in stride(from: 0, to: cg.width, by: step) {
                let i = y * cg.bytesPerRow + x * (cg.bitsPerPixel / 8)
                seen.insert(UInt32(bytes[i]) << 16 | UInt32(bytes[i + 1]) << 8 | UInt32(bytes[i + 2]))
            }
        }
        return seen.count
    }
}

/// A connector that never connects (the pairing page's samples).
private struct NoConnector: Connector {
    func api(base: URL, pin: String, token: @escaping @Sendable () -> String?) -> LinkAPI {
        LinkAPI(baseURL: base, transport: NoTransport(), token: token)
    }

    func probePin(base: URL) async throws -> String { throw TransportError.unreachable("test") }
}

private struct NoTransport: HTTPTransport {
    func send(_ request: HTTPRequest) async throws -> HTTPResponse { throw TransportError.unreachable("test") }
    func openLines(_ request: HTTPRequest) async throws -> HTTPLineStream { throw TransportError.unreachable("test") }
}
