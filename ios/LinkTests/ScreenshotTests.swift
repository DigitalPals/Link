import LinkKit
import LinkUI
import SwiftUI
import UIKit
import XCTest

/// Renders the screens with sample data to PNG, as the iPhone Duo shows them: folded at the
/// outer screen's size (466 × 678 pt), unfolded at the inner screen's (951 × 669 pt, landscape).
/// Names come from `Samples.contacts`, a made-up address book.
/// `ios/scripts/mac shots` sets LINK_SHOTS to the folder for the PNGs; without it the screens
/// are still rendered and checked, but nothing is written.
///
/// These run in the app-hosted target because only a window in the app's scene draws the
/// system's real controls (tab bar, segmented pickers, lists) with drawHierarchy.
@MainActor
final class ScreenshotTests: XCTestCase {
    static let folded = CGSize(width: 466, height: 678)
    static let unfolded = CGSize(width: 951, height: 669)
    /// A small iPhone (375 × 667 pt) upright, and on its side: a compact height.
    static let short = CGSize(width: 375, height: 667)
    static let landscape = CGSize(width: 667, height: 375)

    func testSignedOut() throws {
        try shot("Signed out · light") { SignedOutScreen() }
    }

    func testWelcome() throws {
        try shot("Welcome · light") {
            WelcomeScreen(deviceName: "iPhone Duo")
        }
        try shot("Welcome · dark", dark: true) {
            WelcomeScreen(deviceName: "iPhone Duo")
        }
        try shot("Welcome small iPhone · light", size: Self.short) {
            WelcomeScreen(deviceName: "iPhone Duo")
        }
        try shot("Unfolded welcome · light", unfolded: true) {
            WelcomeScreen(deviceName: "iPhone Duo")
        }
    }

    /// Connect at home: looking, nothing found (and a key that wasn't Link's), an older Link,
    /// Link with its own key and with another one to compare, a Link without a PIN yet, and the
    /// PIN pages with their refusals.
    func testConnectAtHome() throws {
        func page(_ state: PairUiState) -> some View {
            NavigationStack { PairScreen(state: state) }
        }
        try shot("Connect at home searching · light") { page(Samples.pair(.searching)) }
        try shot("Connect at home not found · light") { page(Samples.pair(.notFound)) }
        try shot("Connect at home Wi-Fi required · light") { page(Samples.pair(.notFound, error: PairingText.homeOnly)) }
        try shot("Connect at home not yours · dark", dark: true) { page(Samples.pair(.notFound, error: PairingText.notYours)) }
        try shot("Connect at home older Link · light") { page(Samples.pair(.older)) }
        try shot("Connect at home found · light") { page(Samples.pair(.found)) }
        try shot("Connect at home found · dark", dark: true) { page(Samples.pair(.found)) }
        try shot("Connect at home compare key · light") { page(Samples.pair(.found, key: Samples.otherKey)) }
        try shot("Connect at home compare key · dark", dark: true) { page(Samples.pair(.found, key: Samples.otherKey)) }
        try shot("Connect at home away · light") { page(Samples.pair(.found, error: PairingText.homeOnly)) }
        try shot("Connect at home locked · light") { page(Samples.pair(.locked)) }
        try shot("Connect at home create PIN · light") { page(Samples.pair(.create, digits: 3)) }
        try shot("Connect at home create PIN · dark", dark: true) { page(Samples.pair(.create, digits: 3)) }
        try shot("Connect at home PINs differ · light") { page(Samples.pair(.create, error: PairingText.noMatch)) }
        try shot("Connect at home confirm PIN · light") { page(Samples.pair(.confirm, digits: 5)) }
        try shot("Connect at home enter PIN · light") { page(Samples.pair(.enter, key: Samples.otherKey, digits: 2)) }
        try shot("Connect at home wrong PIN · dark", dark: true) { page(Samples.pair(.enter, error: PairingText.wrongPin)) }
        try shot("Connect at home too many · light") { page(Samples.pair(.enter, error: PairingText.tooMany(840))) }
        try shot("Connect at home joining · light") { page(Samples.pair(.enter, digits: 6, sending: true)) }
        try shot("Connect at home PIN small iPhone · light", size: Self.short) { page(Samples.pair(.enter, digits: 4)) }
        try shot("Connect at home PIN large text · light") { page(Samples.pair(.create, digits: 1)).dynamicTypeSize(.accessibility2) }
        try shot("Unfolded connect at home found · light", unfolded: true) { page(Samples.pair(.found, key: Samples.otherKey)) }
        try shot("Unfolded connect at home PIN · light", unfolded: true) { page(Samples.pair(.enter, digits: 2)) }
    }

    func testEnterCode() throws {
        try shot("Enter code · light") {
            NavigationStack {
                EnterCodeScreen(state: EnterCodeState(address: "10.42.0.40", code: "7KQ4-MZ2X-9TPH"))
            }
        }
    }

    func testServerCheck() throws {
        try shot("Server check · light") {
            NavigationStack { EnterCodeScreen(state: Samples.enterCode) }
        }
    }

    func testPermissions() throws {
        try shot("Permissions · light") {
            PermissionsScreen(state: Samples.permissions)
        }
    }

    // MARK: Contacts and favourites

    func testContacts() throws {
        try shot("Contacts · light") { home(HomeNavigation()) }
        try shot("Contacts · dark", dark: true) { home(HomeNavigation()) }
        try shot("Contacts search · light") { home(HomeNavigation(), contacts: Samples.contactsState(query: "an")) }
        try shot("Contacts search · dark", dark: true) { home(HomeNavigation(), contacts: Samples.contactsState(query: "0612")) }
    }

    func testContactsStates() throws {
        try shot("Contacts not allowed · light") { home(HomeNavigation(), contacts: Samples.contactsState(access: .ask)) }
        try shot("Contacts not allowed · dark", dark: true) { home(HomeNavigation(), contacts: Samples.contactsState(access: .ask)) }
        try shot("Contacts not now · light") { home(HomeNavigation(), contacts: Samples.contactsState(access: .later)) }
        try shot("Contacts limited · light") { home(HomeNavigation(), contacts: Samples.contactsState(access: .limited)) }
        try shot("Contacts loading · light") { home(HomeNavigation(), contacts: Samples.contactsState(loading: true)) }
        try shot("Contacts empty · light") { home(HomeNavigation(), contacts: Samples.contactsState(favourites: [], people: .none)) }
        try shot("Contacts line offline · light") {
            home(HomeNavigation(), contacts: Samples.contactsState(line: .offline, editable: false, offline: true))
        }
        try shot("Contacts line paused · dark", dark: true) { home(HomeNavigation(), contacts: Samples.contactsState(line: .paused)) }
        try shot("Contacts line key changed · light") { home(HomeNavigation(), contacts: Samples.contactsState(line: .pinMismatch)) }
    }

    func testFavourites() throws {
        try shot("Edit favourites · light") { NavigationStack { EditFavouritesScreen(state: Samples.editFavourites()) } }
        try shot("Edit favourites · dark", dark: true) { NavigationStack { EditFavouritesScreen(state: Samples.editFavourites()) } }
        try shot("Edit favourites offline · light") { NavigationStack { EditFavouritesScreen(state: Samples.editFavourites(editable: false)) } }
        try shot("Add favourite · light") { NavigationStack { AddFavouriteScreen(state: Samples.addFavourite) } }
        try shot("Add favourite · dark", dark: true) { NavigationStack { AddFavouriteScreen(state: Samples.addFavourite) } }
    }

    // MARK: Person page

    func testPerson() throws {
        try shot("Person · light") { home(HomeNavigation(contacts: [.person(Samples.sanne)])) }
        try shot("Person · dark", dark: true) { home(HomeNavigation(contacts: [.person(Samples.sanne)])) }
        try shot("Person number · light") { home(HomeNavigation(tab: .recents, recents: [.person(Samples.stranger)])) }
        try shot("Person number · dark", dark: true) { home(HomeNavigation(tab: .recents, recents: [.person(Samples.stranger)])) }
        try shot("Person not callable · light") { home(HomeNavigation(contacts: [.person(Samples.tom)])) }
        try shot("Person not callable · dark", dark: true) { home(HomeNavigation(contacts: [.person(Samples.tom)])) }
        try shot("Person all calls and texts · light") {
            home(HomeNavigation(contacts: [.person(Samples.sanne), .history(Samples.sanne)]))
        }
    }

    // MARK: Keypad

    func testKeypad() throws {
        try shot("Keypad · light") { home(HomeNavigation(tab: .keypad)) }
        try shot("Keypad empty · light") { home(HomeNavigation(tab: .keypad), keypad: KeypadState()) }
        try shot("Keypad suggestions · light") { home(HomeNavigation(tab: .keypad), keypad: Samples.keypadSuggesting) }
        try shot("Keypad suggestions · dark", dark: true) { home(HomeNavigation(tab: .keypad), keypad: Samples.keypadSuggesting) }
        let mobile = DialingProfile.current == .beGeneric ? "+32470123456" : "0698765432"
        try shot("Keypad whole number · light") { home(HomeNavigation(tab: .keypad), keypad: Samples.keypad(input: mobile)) }
        try shot("Keypad contact · dark", dark: true) { home(HomeNavigation(tab: .keypad), keypad: Samples.keypad(input: "0612345678")) }
        try shot("Keypad key changed · light") { home(HomeNavigation(tab: .keypad), keypad: KeypadState(status: .pinMismatch)) }
    }

    // MARK: Recents, Messages, Settings

    func testRecents() throws {
        try shot("Recents · light") { home(HomeNavigation(tab: .recents)) }
        try shot("Recents · dark", dark: true) { home(HomeNavigation(tab: .recents)) }
        try shot("Recents search · light") {
            home(HomeNavigation(tab: .recents), recents: Samples.recents(names: Samples.contacts, query: "06"))
        }
        try shot("Recents line offline · light") {
            home(HomeNavigation(tab: .recents), recents: Samples.recents(offline: true, names: Samples.contacts, line: .offline))
        }
    }

    func testSettings() throws {
        try shot("Settings · light") { home(HomeNavigation(contacts: [.settings])) }
        try shot("Settings Tailscale · dark", dark: true) { home(HomeNavigation(contacts: [.settings]), settings: Self.tailscaleSettings) }
    }

    /// The unified Settings (docs/design/unified-settings): the directory with every link and
    /// its value, search, each of Settings' own pages with its scope, and unfolded the
    /// directory beside the page picked in it.
    func testUnifiedSettings() throws {
        let full = Self.fullSettings
        let directory = HomeNavigation(contacts: [.settings])
        let tall = CGSize(width: 466, height: 1100)
        try shot("Settings directory · light", size: tall, essentials: ["settings connection", "settings phones", "settings server"]) {
            home(directory, settings: full)
        }
        try shot("Settings directory · dark", dark: true, size: tall) { home(directory, settings: full) }
        try shot("Settings directory · folded", essentials: ["settings connection"]) { home(directory, settings: full) }
        try shot("Settings search · light", essentials: ["settings pixel"]) { home(directory, settings: full, settingsQuery: "battery") }
        try shot("Settings search nothing · light") { home(directory, settings: full, settingsQuery: "zzz") }
        try shot("Settings directory phones checking · light", size: tall) {
            var checking = full
            checking.phones = PhonesRowState(checking: true)
            return home(directory, settings: checking)
        }
        for page in [SettingsPage.connection, .ringing, .app, .assistant, .transcripts, .pixel] {
            let nav = HomeNavigation(contacts: [.settings, .settingsPage(page)])
            try shot("Settings page \(page.title) · light", size: tall) { home(nav, settings: full) }
            try shot("Settings page \(page.title) · dark", dark: true, size: tall) { home(nav, settings: full) }
        }
        try shot("Settings page Connection can't reach · light") {
            var down = full
            down.reachable = false
            down.paused = true
            return home(HomeNavigation(contacts: [.settings, .settingsPage(.connection)]), settings: down)
        }
        let quiet = HomeNavigation(contacts: [.settings, .quietHours])
        try shot("Settings quiet hours page · light", size: tall) { home(quiet, quietHours: Samples.quietHours()) }
        try shot("Settings quiet hours page · dark", dark: true, size: tall) { home(quiet, quietHours: Samples.quietHours()) }
        try shot("Settings quiet hours page off · light") { home(quiet, quietHours: Samples.quietHours(.off)) }
        try shot("Settings quiet hours page on · light", essentials: ["quiet hours mode"]) { home(quiet, quietHours: Samples.quietHours(.on)) }

        try shot("Unfolded settings quiet hours · light", unfolded: true) {
            home(HomeNavigation(detail: [.settings, .quietHours]), unfolded: true, settings: full, quietHours: Samples.quietHours())
        }
        try shot("Unfolded settings quiet hours · dark", dark: true, unfolded: true) {
            home(HomeNavigation(detail: [.settings, .quietHours]), unfolded: true, settings: full, quietHours: Samples.quietHours())
        }
        try shot("Unfolded settings connection · light", unfolded: true) {
            home(HomeNavigation(detail: [.settings, .settingsPage(.connection)]), unfolded: true, settings: full)
        }
        try shot("Unfolded settings pixel this pixel · light", unfolded: true) {
            home(HomeNavigation(detail: [.settings, .settingsPage(.pixel), .thisPixel]), unfolded: true, settings: full)
        }
        try shot("Unfolded settings nothing picked · light", unfolded: true) {
            home(HomeNavigation(detail: [.settings]), unfolded: true, settings: full)
        }
        try shot("Unfolded settings search · light", unfolded: true) {
            home(HomeNavigation(detail: [.settings, .settingsPage(.pixel)]), unfolded: true, settings: full, settingsQuery: "pixel")
        }
        try shot("Settings directory large text · light") { home(directory, settings: full).dynamicTypeSize(.accessibility2) }
    }

    /// Settings with every link: a paired Pixel and WhatsApp on Link.
    static var fullSettings: SettingsUiState {
        var s = Samples.pixelSettings(Samples.pixelApplied)
        s.whatsapp = WhatsAppRowState(.connected(syncing: false))
        s.whatsappReplies = false
        return s
    }

    /// Unfolded: the directory's link for the page beside it.
    static func selected(_ nav: HomeNavigation) -> SettingsPage? {
        nav.selectedSetting.flatMap(SettingsPage.init(route:))
    }

    // MARK: Status and the signal bars

    /// The Pixel's bars beside the gear: three bars on 4G, no service, and not current.
    func testSignalBars() throws {
        try shot("Contacts signal · light") { home(HomeNavigation(), signal: Samples.bars()) }
        try shot("Contacts signal · dark", dark: true) { home(HomeNavigation(), signal: Samples.bars()) }
        try shot("Recents no service · light") { home(HomeNavigation(tab: .recents), signal: Samples.bars(Samples.statusNoService)) }
        try shot("Messages signal not current · dark", dark: true) {
            home(HomeNavigation(tab: .messages), signal: Samples.bars(stale: true))
        }
        try shot("Unfolded signal · light", unfolded: true) { home(HomeNavigation(), unfolded: true, signal: Samples.bars()) }
    }

    /// Status from the bars or Settings: all well, the Pixel without service, no Gateway, an
    /// answer that isn't current, an older Link, and the largest text.
    func testStatus() throws {
        let status = HomeNavigation(contacts: [.status])
        try shot("Status · light") { home(status, signal: Samples.bars()) }
        try shot("Status · dark", dark: true) { home(status, signal: Samples.bars()) }
        try shot("Status whole page · light", size: CGSize(width: 466, height: 1500)) { home(status, signal: Samples.bars()) }
        try shot("Status no service · light") { home(status, status: Samples.statusState(Samples.statusNoService)) }
        try shot("Status no service · dark", dark: true) { home(status, status: Samples.statusState(Samples.statusNoService)) }
        try shot("Status no service whole page · dark", dark: true, size: CGSize(width: 466, height: 1500)) {
            home(status, status: Samples.statusState(Samples.statusNoService))
        }
        try shot("Status no Gateway · light", size: CGSize(width: 466, height: 1200)) {
            home(status, status: Samples.statusState(Samples.statusNoGateway))
        }
        try shot("Status not current · light") { home(status, status: Samples.statusState(ageS: 140, stale: true)) }
        try shot("Status older Link · light") { home(status, status: Samples.statusState(nil, notFound: true)) }
        try shot("Status can't reach Link · dark", dark: true) { home(status, status: Samples.statusState(nil, unreachable: true)) }
        try shot("Status large text · light") { home(status, status: Samples.statusState()).dynamicTypeSize(.accessibility2) }
        try shot("Settings with Status · light", size: CGSize(width: 466, height: 1100)) { home(HomeNavigation(contacts: [.settings])) }
        try shot("Status from Settings · light") { home(HomeNavigation(contacts: [.settings, .status])) }
        try shot("Unfolded status · light", unfolded: true) { home(HomeNavigation(detail: [.status]), unfolded: true, signal: Samples.bars()) }
        try shot("Unfolded status · dark", dark: true, unfolded: true) {
            home(HomeNavigation(detail: [.status]), unfolded: true, signal: Samples.bars())
        }
        try shot("Unfolded status from Settings · light", unfolded: true) {
            home(HomeNavigation(detail: [.settings, .status]), unfolded: true, signal: Samples.bars())
        }
    }

    // MARK: Quiet hours

    /// Settings' Ringing › Quiet hours row; the screen off, on, scheduled (on now, and not yet),
    /// a change on its way, a refusal and the From wheel; the keypad's chip; Recents with a
    /// call quiet hours sent to voicemail; an older Link.
    func testQuietHours() throws {
        let screen = HomeNavigation(contacts: [.settings, .quietHours])
        try shot("Settings quiet hours · light", size: CGSize(width: 466, height: 1100)) { home(HomeNavigation(contacts: [.settings])) }
        try shot("Quiet hours off · light") { home(screen, quietHours: Samples.quietHours(.off)) }
        try shot("Quiet hours on · light") { home(screen, quietHours: Samples.quietHours(.on)) }
        try shot("Quiet hours on · dark", dark: true) { home(screen, quietHours: Samples.quietHours(.on)) }
        try shot("Quiet hours scheduled · light") { home(screen, quietHours: Samples.quietHours()) }
        try shot("Quiet hours scheduled · dark", dark: true) { home(screen, quietHours: Samples.quietHours()) }
        try shot("Quiet hours scheduled not yet · light") { home(screen, quietHours: Samples.quietHours(active: false)) }
        try shot("Quiet hours saving · light") { home(screen, quietHours: Samples.quietHours(.off, saving: .mode(.on))) }
        try shot("Quiet hours error · light") {
            home(screen, quietHours: Samples.quietHours(.on, error: SettingsModel.changedElsewhere))
        }
        try shot("Quiet hours from · light", wait: 1.5) {
            home(screen, quietHours: Samples.quietHours()).sheet(isPresented: .constant(true)) {
                QuietHoursTimeSheet(title: "From", time: "22:30")
            }
        }
        try shot("Quiet hours until refused · dark", dark: true, wait: 1.5) {
            home(screen, quietHours: Samples.quietHours()).sheet(isPresented: .constant(true)) {
                QuietHoursTimeSheet(title: "Until", time: "22:30", error: SettingsRules.sameTimes)
            }
        }
        try shot("Quiet hours older Link · light") { home(screen, quietHours: QuietHoursUiState(shown: nil, notFound: true)) }
        try shot("Quiet hours paused · light") { home(screen, quietHours: QuietHoursUiState(shown: nil, error: SettingsModel.paused)) }
        try shot("Quiet hours large text · light") { home(screen, quietHours: Samples.quietHours()).dynamicTypeSize(.accessibility2) }
        try shot("Keypad quiet hours · light") { home(HomeNavigation(tab: .keypad), keypad: Self.quietKeypad) }
        try shot("Keypad quiet hours · dark", dark: true) { home(HomeNavigation(tab: .keypad), keypad: Self.quietKeypad) }
        try shot("Compact short keypad quiet hours · light", size: Self.short, essentials: ["status", "quiet hours", "call"]) {
            home(HomeNavigation(tab: .keypad), keypad: KeypadState(status: .offline, quietHours: true))
        }
        try shot("Unfolded quiet hours · light", unfolded: true) {
            home(HomeNavigation(detail: [.settings, .quietHours]), unfolded: true, quietHours: Samples.quietHours(.on))
        }
        try shot("Unfolded keypad quiet hours · light", unfolded: true) { home(HomeNavigation(), unfolded: true, keypad: Self.quietKeypad) }
        // A long line status with large text: the chips go one under the other, both whole.
        try shot("Keypad quiet hours large text · light", essentials: ["status", "quiet hours", "call"]) {
            home(HomeNavigation(tab: .keypad), keypad: KeypadState(input: "0201234567", status: .pushNotSetUp, quietHours: true))
                .dynamicTypeSize(.accessibility2)
        }
        try shot("Recents quiet hours · light") {
            home(HomeNavigation(tab: .recents), recents: Samples.recents(names: Samples.contacts, quietHours: true))
        }
        try shot("Recents quiet hours · dark", dark: true) {
            home(HomeNavigation(tab: .recents), recents: Samples.recents(expandedId: "q1", names: Samples.contacts, quietHours: true))
        }
    }

    // MARK: This Pixel

    /// Settings › Gateway › This Pixel (docs/pixel-management.md): Settings before (no row) and
    /// after (the row, and its mark when something needs a look); the page as the contract's
    /// fixture has it (one choice changed on the Pixel, Apply again), applied, waiting for the
    /// Pixel, waiting for the owner's OK on the Pixel, not available and not known, all off, an
    /// older Link Gateway that doesn't report, the Pixel offline, Link not answering, a change
    /// on its way, a refused change, an older Link, large text, dark and unfolded.
    func testThisPixel() throws {
        let settings = HomeNavigation(contacts: [.settings, .settingsPage(.pixel)])
        let page = HomeNavigation(contacts: [.settings, .thisPixel])
        let tall = CGSize(width: 466, height: 1100)
        let full = CGSize(width: 466, height: 1500)
        try shot("This Pixel settings before · light", size: tall) { home(settings) }
        try shot("This Pixel settings after · light", size: tall, essentials: ["this pixel"]) {
            home(settings, settings: Samples.pixelSettings(Samples.pixelApplied))
        }
        try shot("This Pixel settings after · dark", dark: true, size: tall, essentials: ["this pixel"]) {
            home(settings, settings: Samples.pixelSettings(Samples.pixelApplied))
        }
        try shot("This Pixel settings attention · light", size: tall, essentials: ["this pixel"]) {
            home(settings, settings: Samples.pixelSettings())
        }
        try shot("This Pixel changed · light", essentials: ["silent", "screen", "media"]) { home(page) }
        try shot("This Pixel changed full · light", size: full) { home(page) }
        try shot("This Pixel changed full · dark", dark: true, size: full) { home(page) }
        try shot("This Pixel applied · light", size: full) { home(page, thisPixel: Samples.thisPixel(Samples.gatewayStatus(Samples.pixelApplied))) }
        try shot("This Pixel pending · light", size: full) { home(page, thisPixel: Samples.thisPixel(Samples.gatewayStatus(Samples.pixelPending))) }
        try shot("This Pixel needs consent · light", size: full, essentials: ["consent"]) {
            home(page, thisPixel: Samples.thisPixel(Samples.gatewayStatus(Samples.pixelNeedsConsent)))
        }
        try shot("This Pixel unavailable · light", size: full, essentials: ["apply again"]) {
            home(page, thisPixel: Samples.thisPixel(Samples.gatewayStatus(Samples.pixelUnavailable)))
        }
        try shot("This Pixel all off · light", size: full) { home(page, thisPixel: Samples.thisPixel(Samples.gatewayStatus(Samples.pixelOff))) }
        var unreported = Samples.pixelApplied
        unreported.report = nil
        try shot("This Pixel not reported · light", size: full) {
            home(page, thisPixel: Samples.thisPixel(Samples.gatewayStatus(unreported, appVersion: "0.18.0")))
        }
        try shot("This Pixel offline · light", size: full) {
            home(page, thisPixel: Samples.thisPixel(Samples.gatewayStatus(unreported, fresh: false)))
        }
        try shot("This Pixel not current · light", size: full) { home(page, thisPixel: Samples.thisPixel(stale: true, ageS: 95)) }
        try shot("This Pixel saving · light", essentials: ["media"]) {
            home(page, thisPixel: Samples.thisPixel(Samples.gatewayStatus(Samples.pixelApplied), pending: .set(.media, true)))
        }
        try shot("This Pixel restoring · light", size: full) {
            home(page, thisPixel: Samples.thisPixel(Samples.gatewayStatus(Samples.pixelApplied), pending: .restore))
        }
        try shot("This Pixel refused · light", size: full) { home(page, thisPixel: Samples.thisPixel(error: PixelModel.changedElsewhere)) }
        try shot("This Pixel older Link · light") { home(page, thisPixel: Samples.thisPixel(nil, notFound: true)) }
        try shot("This Pixel unreachable · light") { home(page, thisPixel: Samples.thisPixel(nil, unreachable: true)) }
        try shot("This Pixel large text · light", size: CGSize(width: 466, height: 2400)) {
            home(page).dynamicTypeSize(.accessibility2)
        }
        try shot("Unfolded this pixel · light", unfolded: true) { home(HomeNavigation(detail: [.settings, .thisPixel]), unfolded: true) }
    }

    // MARK: Pixel battery and Phones

    /// Settings' Pixel battery section (on at 85%, and off with a refused change) and its
    /// Phones row (and why it didn't open).
    func testSettingsPixelBatteryAndPhones() throws {
        let settings = HomeNavigation(contacts: [.settings, .settingsPage(.pixel)])
        try shot("Settings pixel battery · light", size: CGSize(width: 466, height: 1500)) { home(settings) }
        try shot("Settings pixel battery · dark", dark: true, size: CGSize(width: 466, height: 1500)) { home(settings) }
        var off = Samples.settings
        off.batteryCare = BatteryCareUiState(care: BatteryCare(enabled: false, limitPercent: 80), error: SettingsModel.changedElsewhere)
        off.phones = PhonesRowState(message: PhonesRules.setScreenLock)
        try shot("Settings pixel battery off, no screen lock · light", size: CGSize(width: 466, height: 1500)) { home(settings, settings: off) }
        try shot("Settings no screen lock · light", size: CGSize(width: 466, height: 1100), essentials: ["settings phones"]) {
            home(HomeNavigation(contacts: [.settings]), settings: off)
        }
        try shot("Unfolded settings pixel battery · light", unfolded: true) {
            home(HomeNavigation(detail: [.settings, .settingsPage(.pixel)]), unfolded: true)
        }
    }

    /// Phones: the list, shut (before the check, and without a screen lock), a phone's sheet,
    /// Remove's confirm, Add a phone, the code (and the code hidden for the app switcher), and
    /// the refusals.
    func testPhones() throws {
        let phones = HomeNavigation(contacts: [.settings, .phones])
        let rows = try XCTUnwrap(Samples.phones().phones)
        try shot("Phones · light") { home(phones) }
        try shot("Phones · dark", dark: true) { home(phones) }
        try shot("Phones locked · light") { home(phones, phones: Samples.phones(unlocked: false)) }
        try shot("Phones no screen lock · dark", dark: true) {
            home(phones, phones: Samples.phones(unlocked: false, lockMessage: PhonesRules.setScreenLock))
        }
        try shot("Phones this phone refused · light") { home(phones, phones: Samples.phones(error: PhonesRules.thisPhone)) }
        try shot("Phones older Link · light") { home(phones, phones: Samples.phones(notFound: true)) }
        try shot("Phones large text · light") { home(phones).dynamicTypeSize(.accessibility2) }
        try shot("Unfolded phones · light", unfolded: true) { home(HomeNavigation(detail: [.settings, .phones]), unfolded: true) }
        try shot("Phone · light", wait: 1.5) {
            home(phones).sheet(isPresented: .constant(true)) { PhoneSheet(phone: rows[0]) }
        }
        try shot("Phone this phone · dark", dark: true, wait: 1.5) {
            home(phones).sheet(isPresented: .constant(true)) { PhoneSheet(phone: rows[1]) }
        }
        try shot("Phone disabled · light", wait: 1.5) {
            home(phones).sheet(isPresented: .constant(true)) { PhoneSheet(phone: rows[2]) }
        }
        try shot("Phone remove · light", wait: 1.5) {
            home(phones).sheet(isPresented: .constant(true)) { PhoneSheet(phone: rows[0], confirming: true) }
        }
        try shot("Add a phone · light", wait: 1.5) {
            home(phones).sheet(isPresented: .constant(true)) { AddPhoneSheet(name: "Work iPhone") }
        }
        try shot("Add a phone away from home · dark", dark: true, wait: 1.5) {
            home(phones).sheet(isPresented: .constant(true)) { AddPhoneSheet(error: PhonesRules.homeOnly, name: "Work iPhone") }
        }
        let code = Samples.phones(code: true).code
        try shot("Add a phone code · light", wait: 1.5) {
            home(phones).sheet(isPresented: .constant(true)) { AddPhoneSheet(code: code, now: Samples.phonesNow) }
        }
        try shot("Add a phone code · dark", dark: true, wait: 1.5) {
            home(phones).sheet(isPresented: .constant(true)) { AddPhoneSheet(code: code, now: Samples.phonesNow) }
        }
        try shot("Add a phone code hidden · light", wait: 1.5) {
            home(phones).sheet(isPresented: .constant(true)) { AddPhoneSheet(code: code, hidden: true, now: Samples.phonesNow) }
        }
        try shot("Add a phone code ran out · light", wait: 1.5) {
            home(phones).sheet(isPresented: .constant(true)) { AddPhoneSheet(code: code, now: code?.expiresAt) }
        }
    }

    /// Phones › Joining at home: the PIN set (Add a phone hidden), not set, away from home; the
    /// PIN sheet's steps, a refusal and the saved PIN.
    func testPhonesPin() throws {
        let phones = HomeNavigation(contacts: [.settings, .phones])
        try shot("Phones PIN set · light", size: CGSize(width: 466, height: 900)) { home(phones, phones: Samples.phones(pin: .set)) }
        try shot("Phones PIN set · dark", dark: true, size: CGSize(width: 466, height: 900)) { home(phones, phones: Samples.phones(pin: .set)) }
        try shot("Phones PIN not set · light", size: CGSize(width: 466, height: 900)) { home(phones, phones: Samples.phones(pin: .notSet)) }
        try shot("Phones PIN away · light", size: CGSize(width: 466, height: 900)) { home(phones, phones: Samples.phones(pin: .homeOnly)) }
        try shot("Unfolded phones PIN set · light", unfolded: true) {
            home(HomeNavigation(detail: [.settings, .phones]), unfolded: true, phones: Samples.phones(pin: .set))
        }
        func sheet(_ change: PinChangeState) -> some View {
            home(phones, phones: Samples.phones(pin: .set)).sheet(isPresented: .constant(true)) { PinChangeSheet(state: change) }
        }
        try shot("PIN change current · light", wait: 1.5) { sheet(PinChangeState(step: .current, changing: true, digits: 2)) }
        try shot("PIN change new · dark", dark: true, wait: 1.5) { sheet(PinChangeState(step: .new, changing: true, digits: 4)) }
        try shot("PIN change wrong current · light", wait: 1.5) {
            sheet(PinChangeState(step: .current, changing: true, error: PairingText.wrongCurrent))
        }
        try shot("PIN set again · light", wait: 1.5) { sheet(PinChangeState(step: .again, changing: false, digits: 6, busy: true)) }
        try shot("PIN saved · light", wait: 1.5) { sheet(PinChangeState(step: .done, changing: true)) }
    }

    // MARK: Transcripts

    /// Settings' Transcripts switch (on, and off with a change on its way refused), Recents
    /// with its marks and an opened row's Transcript button, a person page's marked calls, and
    /// every state of a call's detail.
    func testTranscripts() throws {
        let settings = HomeNavigation(contacts: [.settings, .settingsPage(.transcripts)])
        try shot("Settings transcripts · light", size: CGSize(width: 466, height: 1500)) { home(settings) }
        try shot("Settings transcripts · dark", dark: true, size: CGSize(width: 466, height: 1500)) { home(settings) }
        var off = Samples.settings
        off.transcripts = TranscriptsUiState(transcripts: Transcripts(enabled: false), error: SettingsModel.changedElsewhere)
        try shot("Settings transcripts off · light", size: CGSize(width: 466, height: 1500)) { home(settings, settings: off) }

        let recents = HomeNavigation(tab: .recents)
        try shot("Recents transcripts · light") { home(recents, recents: Samples.recents(expandedId: "a2", names: Samples.contacts)) }
        try shot("Recents transcripts · dark", dark: true) { home(recents, recents: Samples.recents(expandedId: "a2", names: Samples.contacts)) }
        try shot("Recents transcribing · light") { home(recents, recents: Samples.recents(expandedId: "a3", names: Samples.contacts)) }
        try shot("Person transcripts · light", size: CGSize(width: 466, height: 1500)) { home(HomeNavigation(contacts: [.person(Samples.sanne)])) }

        let detail = HomeNavigation(tab: .recents, recents: [.transcript("a2")])
        try shot("Transcript · light") { home(detail) }
        try shot("Transcript · dark", dark: true) { home(detail) }
        try shot("Transcript large text · light") { home(detail).dynamicTypeSize(.accessibility2) }
        try shot("Transcript whole · light", size: CGSize(width: 466, height: 1100)) { home(detail) }
        try shot("Transcript no speech · light") { home(detail, transcript: Samples.transcriptState(silent: true)) }
        try shot("Transcript loading · light") { home(detail, transcript: Samples.transcriptState(.loading)) }
        try shot("Transcript pending · light") { home(detail, transcript: Samples.transcriptState(.pending)) }
        try shot("Transcript pending · dark", dark: true) { home(detail, transcript: Samples.transcriptState(.pending)) }
        try shot("Transcript failed · light") { home(detail, transcript: Samples.transcriptState(.failed)) }
        try shot("Transcript not found · light") { home(detail, transcript: Samples.transcriptState(.notFound)) }
        try shot("Transcript unreachable · light") { home(detail, transcript: Samples.transcriptState(.unreachable)) }
        try shot("Unfolded transcript · light", unfolded: true) {
            home(HomeNavigation(list: .recents, detail: [.transcript("a2")]), unfolded: true, recents: Samples.recents(selectedId: "a2", names: Samples.contacts))
        }
    }

    // MARK: Correcting transcripts

    /// A transcript that takes corrections (with the offer to spell the caller's name), the
    /// summary being made again, Correct transcript with a spelling to remember, and Settings'
    /// Vocabulary row and screen.
    // MARK: Link AI

    /// Recents' Conversations: what was said, searched on Link while the list filters names
    /// and numbers; searching, nothing found, a failure, and a query too long.
    func testConversationSearch() throws {
        let recents = HomeNavigation(tab: .recents)
        func state(_ c: ConversationResultsUiState) -> RecentsUiState {
            Samples.recents(names: Samples.contacts, query: c.query, assistant: true, conversations: c)
        }
        try shot("Recents conversations · light") { home(recents, recents: state(Samples.conversationResults())) }
        try shot("Recents conversations · dark", dark: true) { home(recents, recents: state(Samples.conversationResults())) }
        try shot("Recents conversations searching · light") { home(recents, recents: state(Samples.conversationResults(searching: true))) }
        try shot("Recents conversations none · light") { home(recents, recents: state(Samples.conversationResults(query: "verjaardag", none: true))) }
        try shot("Recents conversations failed · light") {
            home(recents, recents: state(Samples.conversationResults(error: ConversationSearchRules.unreachable)))
        }
        try shot("Recents conversations large text · light") {
            home(recents, recents: state(Samples.conversationResults())).dynamicTypeSize(.accessibility2)
        }
        try shot("Unfolded recents conversations · light", unfolded: true) {
            home(
                HomeNavigation(list: .recents, detail: [.transcript("a2")]), unfolded: true,
                recents: Samples.recents(selectedId: "a2", names: Samples.contacts, query: "afspraak", assistant: true, conversations: Samples.conversationResults())
            )
        }
    }

    /// The call's detail's Follow up (Call back says which number), and its sheet: a reminder
    /// from a summary whose day has no date (check it), an event from one with a clear date,
    /// the summary added to the notes, and iOS saying no.
    func testFollowUp() throws {
        let detail = HomeNavigation(tab: .recents, recents: [.transcript("a2")])
        var transcript = Samples.transcriptState()
        if DialingProfile.current == .beGeneric {
            XCTAssertNil(transcript.followUp?.callBack, "The original Dutch caller must not be callable")
            transcript.followUp?.callBack = FollowUpRules.suggestedCallBack(message: nil, caller: "+32470123456")
        }
        try shot("Transcript follow up · light", size: CGSize(width: 466, height: 1100), essentials: ["follow up", "call back number"]) {
            home(detail, transcript: transcript)
        }
        try shot("Transcript follow up · dark", dark: true, size: CGSize(width: 466, height: 1100)) { home(detail) }
        try shot("Transcript follow up large text · light", size: CGSize(width: 466, height: 1500)) { home(detail).dynamicTypeSize(.accessibility2) }
        let reminder = Samples.followUpDraft(.reminder)
        let event = Samples.followUpDraft(.event, dated: true)
        let added = Samples.followUpDraft(.event, dated: true, summary: true)
        let tall = CGSize(width: 466, height: 1000)
        try shot("Follow up reminder · light", essentials: ["date doubt"]) { FollowUpSheet(draft: reminder) }
        try shot("Follow up reminder · dark", dark: true, essentials: ["date doubt"]) { FollowUpSheet(draft: reminder) }
        try shot("Follow up event · light", essentials: ["include summary"]) { FollowUpSheet(draft: event) }
        try shot("Follow up event · dark", dark: true, essentials: ["include summary"]) { FollowUpSheet(draft: event) }
        try shot("Follow up summary added · light", size: tall) { FollowUpSheet(draft: added) }
        try shot("Follow up summary added · dark", dark: true, size: tall) { FollowUpSheet(draft: added) }
        try shot("Follow up large text · light", size: CGSize(width: 466, height: 1500)) {
            FollowUpSheet(draft: reminder).dynamicTypeSize(.accessibility2)
        }
        try shot("Follow up not allowed · light") { FollowUpSheet(draft: event, error: FollowUpRules.denied(.event)) }
        // 02:30 on the night the clocks go back happens twice; an appointment there isn't.
        let clockChange = Samples.followUpDraft(.event, from: Samples.clockChangeSummary)
        try shot("Follow up clock change · light", essentials: ["date doubt"]) { FollowUpSheet(draft: clockChange) }
        try shot("Follow up clock change · dark", dark: true, essentials: ["date doubt"]) { FollowUpSheet(draft: clockChange) }
        try shot("Follow up clock change large text · light", size: CGSize(width: 466, height: 1500)) {
            FollowUpSheet(draft: clockChange).dynamicTypeSize(.accessibility2)
        }
        try shot("Follow up no appointment · light", essentials: ["date doubt"]) {
            FollowUpSheet(draft: Samples.followUpDraft(.event, from: Samples.noAppointmentSummary))
        }
        // “11 uur 's nachts” could be 11:00 or 23:00: never filled in as the morning.
        let night = Samples.followUpDraft(.event, from: "Sanne haalt Alex op van Schiphol.\n\nAfspraak: 18 maart 2030 om 11 uur 's nachts bij de aankomsthal.")
        try shot("Follow up night · light", essentials: ["date doubt"]) { FollowUpSheet(draft: night) }
        try shot("Follow up night · dark", dark: true, essentials: ["date doubt"]) { FollowUpSheet(draft: night) }
        // Alex sets 02:30 on that night himself: Add says so instead of picking one of the two.
        var twice = clockChange
        twice.start = Timestamp.parse("2030-10-27T00:30:00Z")!
        twice.end = Timestamp.parse("2030-10-27T02:00:00Z")!
        try shot("Follow up time happens twice · light", size: tall) {
            FollowUpSheet(draft: twice, error: FollowUpRules.check(twice, zone: Samples.timeZone), dateChanged: true)
                .environment(\.timeZone, Samples.timeZone)
        }
        try shot("Follow up time happens twice · dark", dark: true, size: tall) {
            FollowUpSheet(draft: twice, error: FollowUpRules.check(twice, zone: Samples.timeZone), dateChanged: true)
                .environment(\.timeZone, Samples.timeZone)
        }
    }

    /// Settings › Link AI: all well, things that need a look, the budget passed, an older Link
    /// and one without the settings group, and the Settings row.
    func testLinkAI() throws {
        let screen = HomeNavigation(contacts: [.settings, .linkAI])
        let tall = CGSize(width: 466, height: 2200)
        try shot("Link AI · light") { home(screen) }
        try shot("Link AI · dark", dark: true) { home(screen) }
        try shot("Link AI whole page · light", size: tall) { home(screen) }
        try shot("Link AI whole page · dark", dark: true, size: tall) { home(screen) }
        try shot("Link AI issues · light", size: CGSize(width: 466, height: 1100)) {
            home(screen, linkAI: Samples.linkAI(issues: ["openai_unavailable", "summaries_failing", "budget_warning"], estimatedCents: 850))
        }
        try shot("Link AI issues · dark", dark: true, size: CGSize(width: 466, height: 1100)) {
            home(screen, linkAI: Samples.linkAI(issues: ["transcription_stalled"], estimatedCents: 820))
        }
        try shot("Link AI OpenAI issue · dark", dark: true, size: CGSize(width: 466, height: 1100)) {
            home(screen, linkAI: Samples.linkAI(issues: ["openai_unavailable"], estimatedCents: 850))
        }
        try shot("Link AI OpenAI issue large text · light", size: CGSize(width: 466, height: 1500)) {
            home(screen, linkAI: Samples.linkAI(issues: ["openai_unavailable"], estimatedCents: 850)).dynamicTypeSize(.accessibility2)
        }
        // Link sees the AI worker gone or behind, maybe with no recorded call waiting.
        let stalled = Samples.linkAI(issues: ["transcription_stalled"])
        try shot("Link AI transcription issue · light", size: CGSize(width: 466, height: 1100)) { home(screen, linkAI: stalled) }
        try shot("Link AI transcription issue · dark", dark: true, size: CGSize(width: 466, height: 1100)) { home(screen, linkAI: stalled) }
        var noRate = Samples.aiSettings
        noRate.rateCentsPerMinute = 0
        try shot("Link AI budget without rate · light", essentials: ["budget without rate"]) {
            home(screen, linkAI: Samples.linkAI(settings: noRate, estimatedCents: 0))
        }
        try shot("Link AI budget without rate · dark", dark: true, essentials: ["budget without rate"]) {
            home(screen, linkAI: Samples.linkAI(settings: noRate, estimatedCents: 0))
        }
        try shot("Link AI budget without rate whole page · light", size: tall) { home(screen, linkAI: Samples.linkAI(settings: noRate, estimatedCents: 0)) }
        // Link's earlier warning, from before the rate went to 0: only the missing rate is said.
        let cachedWarning = Samples.linkAI(settings: noRate, issues: ["budget_warning"], estimatedCents: 850)
        try shot("Link AI cached budget warning without rate · light", size: CGSize(width: 466, height: 1100), essentials: ["budget without rate"]) {
            home(screen, linkAI: cachedWarning)
        }
        try shot("Link AI cached budget warning without rate · dark", dark: true, size: CGSize(width: 466, height: 1100), essentials: ["budget without rate"]) {
            home(screen, linkAI: cachedWarning)
        }
        try shot("Link AI older Link · light") { home(screen, linkAI: Samples.linkAI(settings: nil, statusNotFound: true)) }
        try shot("Link AI status unreachable · light") { home(screen, linkAI: Samples.linkAI(statusFailed: true)) }
        try shot("Link AI refused · light", size: tall) { home(screen, linkAI: Samples.linkAI(error: SettingsModel.changedElsewhere)) }
        try shot("Link AI large text · light") { home(screen).dynamicTypeSize(.accessibility2) }
        try shot("Unfolded Link AI · light", unfolded: true) { home(HomeNavigation(detail: [.settings, .linkAI]), unfolded: true) }
        var attention = Samples.settings
        attention.linkAI = LinkAIRowState(summary: AIRules.issueTitle(.budgetWarning), attention: true)
        try shot("Settings Link AI · light", size: CGSize(width: 466, height: 2000)) { home(HomeNavigation(contacts: [.settings])) }
        try shot("Settings Link AI attention · dark", dark: true, size: CGSize(width: 466, height: 2000)) {
            home(HomeNavigation(contacts: [.settings]), settings: attention)
        }
        var worker = Samples.settings
        worker.linkAI = LinkAIRowState(status: stalled.status, settings: stalled.settings)
        // Tall enough to reach the row under Assistant.
        try shot("Settings Link AI transcription issue · light", size: CGSize(width: 466, height: 2400), essentials: ["settings linkAI"]) {
            home(HomeNavigation(contacts: [.settings]), settings: worker)
        }
        try shot("Settings Link AI transcription issue · dark", dark: true, size: CGSize(width: 466, height: 2400), essentials: ["settings linkAI"]) {
            home(HomeNavigation(contacts: [.settings]), settings: worker)
        }
        var unpriced = Samples.settings
        unpriced.linkAI = LinkAIRowState(status: cachedWarning.status, settings: cachedWarning.settings)
        try shot("Settings Link AI budget without rate · light", size: CGSize(width: 466, height: 2400), essentials: ["settings linkAI"]) {
            home(HomeNavigation(contacts: [.settings]), settings: unpriced)
        }
        try shot("Settings Link AI budget without rate · dark", dark: true, size: CGSize(width: 466, height: 2400), essentials: ["settings linkAI"]) {
            home(HomeNavigation(contacts: [.settings]), settings: unpriced)
        }
    }

    func testTranscriptEditing() throws {
        let detail = HomeNavigation(tab: .recents, recents: [.transcript("a2")])
        let editable = Samples.transcriptState(editable: true)
        try shot("Transcript editable · light", size: CGSize(width: 466, height: 1300)) { home(detail, transcript: editable) }
        try shot("Transcript editable · dark", dark: true, size: CGSize(width: 466, height: 1300)) { home(detail, transcript: editable) }
        try shot("Transcript editable large text · light") { home(detail, transcript: editable).dynamicTypeSize(.accessibility2) }
        try shot("Transcript summary updating · light") { home(detail, transcript: Samples.transcriptState(updating: true)) }
        try shot("Transcript summary updating · dark", dark: true) { home(detail, transcript: Samples.transcriptState(updating: true)) }
        try shot("Unfolded transcript editable · light", unfolded: true) {
            home(
                HomeNavigation(list: .recents, detail: [.transcript("a2")]), unfolded: true, recents: Samples.recents(selectedId: "a2", names: Samples.contacts),
                transcript: Samples.transcriptState(editable: true, caller: false)
            )
        }

        let turn = Samples.editTurn
        try shot("Correct transcript · light") {
            TranscriptEditSheet(turn: turn, text: "Neem jij het toetje mee?", remember: true, spelling: "toetje")
        }
        try shot("Correct transcript · dark", dark: true) {
            TranscriptEditSheet(turn: turn, text: "Neem jij het toetje mee?", remember: true, spelling: "toetje")
        }
        try shot("Correct transcript refused · light") {
            TranscriptEditSheet(
                turn: turn, text: "Neem jij het toetje mee?", remember: true, spelling: "Neem jij het toetje mee alsjeblieft ja",
                error: TranscriptEditRules.notASentence
            )
        }
        try shot("Correct transcript large text · light") {
            TranscriptEditSheet(turn: turn).dynamicTypeSize(.accessibility2)
        }

        let settings = HomeNavigation(contacts: [.settings, .settingsPage(.transcripts)])
        try shot("Settings vocabulary · light", size: CGSize(width: 466, height: 1500)) { home(settings) }
        let vocabulary = HomeNavigation(contacts: [.settings, .settingsPage(.transcripts), .vocabulary])
        try shot("Vocabulary · light") { home(vocabulary) }
        try shot("Vocabulary · dark", dark: true) { home(vocabulary) }
        try shot("Vocabulary empty · light") { home(vocabulary, vocabulary: VocabularyUiState()) }
        try shot("Vocabulary refused · light") {
            home(vocabulary, vocabulary: VocabularyUiState(terms: Samples.vocabulary.terms, error: VocabularyRules.duplicate))
        }
        try shot("Vocabulary older link · light") { home(vocabulary, vocabulary: VocabularyUiState(editable: false, notFound: true)) }
        try shot("Vocabulary unreachable · light") { home(vocabulary, vocabulary: VocabularyUiState(editable: false, offline: true)) }
        try shot("Vocabulary large text · light") { home(vocabulary).dynamicTypeSize(.accessibility2) }
        try shot("Unfolded vocabulary · light", unfolded: true) { home(HomeNavigation(detail: [.settings, .settingsPage(.transcripts), .vocabulary]), unfolded: true) }
    }

    // MARK: The assistant

    /// Settings › Assistant (on, and off with a refused change), Recents with the assistant's
    /// calls, an urgent mark and the bar while it answers, a call's detail with the message
    /// first, and the screened ring.
    func testReceptionist() throws {
        let settings = HomeNavigation(contacts: [.settings, .settingsPage(.assistant)])
        try shot("Settings assistant · light", size: CGSize(width: 466, height: 1900)) { home(settings) }
        try shot("Settings assistant · dark", dark: true, size: CGSize(width: 466, height: 1900)) { home(settings) }
        var off = Samples.settings
        off.receptionist = ReceptionistUiState(
            receptionist: Receptionist(enabled: false, answerAfterS: 15, duringQuietHours: true), error: SettingsModel.changedElsewhere
        )
        try shot("Settings assistant off · light", size: CGSize(width: 466, height: 1900)) { home(settings, settings: off) }

        let recents = HomeNavigation(tab: .recents)
        let names = Samples.contacts
        try shot("Recents assistant · light") {
            home(recents, recents: Samples.recents(expandedId: "r1", names: names, assistant: true, assistantCall: Samples.assistantCall))
        }
        try shot("Recents assistant · dark", dark: true) {
            home(recents, recents: Samples.recents(expandedId: "r1", names: names, assistant: true, assistantCall: Samples.assistantCall))
        }
        try shot("Recents put through · light") { home(recents, recents: Samples.recents(expandedId: "r2", names: names, assistant: true)) }
        // The assistant couldn't answer a withheld call (missed), next to one where it stopped
        // working after answering.
        try shot("Recents assistant couldn't answer · light") {
            home(recents, recents: Samples.recents(names: names, assistant: true, unanswered: true))
        }
        try shot("Recents assistant couldn't answer · dark", dark: true) {
            home(recents, recents: Samples.recents(names: names, assistant: true, unanswered: true))
        }
        try shot("Recents assistant couldn't answer large text · light") {
            home(recents, recents: Samples.recents(names: names, assistant: true, unanswered: true)).dynamicTypeSize(.accessibility2)
        }
        try shot("Compact recents assistant couldn't answer · light", size: Self.short) {
            home(recents, recents: Samples.recents(names: names, assistant: true, unanswered: true))
        }
        // Opened: when it was, and no claim that a phone rang.
        try shot("Recents assistant couldn't answer expanded · light") {
            home(recents, recents: Samples.recents(expandedId: "u1", names: names, assistant: true, unanswered: true))
        }
        try shot("Recents assistant couldn't answer expanded · dark", dark: true) {
            home(recents, recents: Samples.recents(expandedId: "u1", names: names, assistant: true, unanswered: true))
        }
        try shot("Assistant couldn't answer · light") { CallScreen(call: Samples.assistantUnanswered, now: Samples.now) }
        try shot("Assistant couldn't answer · dark", dark: true) { CallScreen(call: Samples.assistantUnanswered, now: Samples.now) }

        let detail = HomeNavigation(tab: .recents, recents: [.transcript("r1")])
        try shot("Assistant message · light") { home(detail, transcript: Samples.assistantDetailState()) }
        try shot("Assistant message · dark", dark: true) { home(detail, transcript: Samples.assistantDetailState()) }
        try shot("Assistant message whole · light", size: CGSize(width: 466, height: 1300)) { home(detail, transcript: Samples.assistantDetailState()) }
        try shot("Assistant message pending · light") { home(detail, transcript: Samples.assistantDetailState(.pending)) }
        try shot("Assistant no message · light") { home(detail, transcript: Samples.assistantDetailState(entryId: "r3")) }
        // Eva left a number Link won't call, or none: Call back offers the number she called from.
        let otherNumber = Samples.assistantDetailState(callback: "0900 1234567")
        try shot("Assistant message other number · light") { home(detail, transcript: otherNumber) }
        try shot("Assistant message other number · dark", dark: true) { home(detail, transcript: otherNumber) }
        try shot("Assistant message other number large text · light", size: CGSize(width: 466, height: 1300)) {
            home(detail, transcript: otherNumber).dynamicTypeSize(.accessibility2)
        }
        try shot("Assistant message without number · light") { home(detail, transcript: Samples.assistantDetailState(callback: "")) }
        try shot("Unfolded assistant message · light", unfolded: true) {
            home(
                HomeNavigation(list: .recents, detail: [.transcript("r1")]), unfolded: true,
                recents: Samples.recents(selectedId: "r1", names: names, assistant: true), transcript: Samples.assistantDetailState()
            )
        }

        try shot("Incoming screened · light") { CallScreen(call: Samples.ringingScreened, now: Samples.now) }
        try shot("Incoming screened · dark", dark: true) { CallScreen(call: Samples.ringingScreened, now: Samples.now) }
        try shot("Assistant answered · light") { CallScreen(call: Samples.assistantAnswered, now: Samples.now) }
    }

    /// Suspected spam (contract 4.19): Settings' switch, Recents with labelled calls (a folded
    /// row shows it when one of its calls has it), the assistant's call with the label, and the
    /// call screens. "Before" is the same data as an app or a Link from before the label shows it.
    func testSuspectedSpam() throws {
        let settings = HomeNavigation(contacts: [.settings, .settingsPage(.assistant)])
        let tall = CGSize(width: 466, height: 1900)
        try shot("Spam settings before · light", size: tall) { home(settings, settings: Samples.spamSettings(nil)) }
        try shot("Spam settings after · light", size: tall) { home(settings, settings: Samples.spamSettings()) }
        try shot("Spam settings after · dark", dark: true, size: tall) { home(settings, settings: Samples.spamSettings()) }

        let recents = HomeNavigation(tab: .recents)
        let names = Samples.contacts
        func list(expanded: String? = nil, labels: Bool = true) -> RecentsUiState {
            Samples.recents(
                expandedId: expanded, names: names, assistant: true, assistantCall: Samples.spamAssistantCall, spam: true, spamLabels: labels
            )
        }
        try shot("Spam recents before · light") { home(recents, recents: list(labels: false)) }
        try shot("Spam recents after · light") { home(recents, recents: list()) }
        try shot("Spam recents after · dark", dark: true) { home(recents, recents: list()) }
        try shot("Spam recents opened · light") { home(recents, recents: list(expanded: "s2")) }
        try shot("Spam recents large text before · light") { home(recents, recents: list(labels: false)).dynamicTypeSize(.accessibility1) }
        try shot("Spam recents large text · light") { home(recents, recents: list()).dynamicTypeSize(.accessibility1) }

        let view = HomeNavigation(tab: .recents, recents: [.assistantCall("s9")])
        var before = Samples.spamLiveCall()
        before.suspectedSpam = false
        try shot("Spam assistant call before · light", essentials: ["pick up"]) { home(view, live: before) }
        try shot("Spam assistant call after · light", essentials: ["pick up"]) { home(view, live: Samples.spamLiveCall()) }
        try shot("Spam assistant call after · dark", dark: true, essentials: ["pick up"]) { home(view, live: Samples.spamLiveCall()) }
        try shot("Compact landscape spam assistant call · light", size: Self.landscape, essentials: ["pick up"]) {
            home(view, live: Samples.spamLiveCall())
        }

        try shot("Spam incoming · light", essentials: ["answer", "decline"]) {
            CallScreen(call: Samples.ringingSpam, now: Samples.now, declineToAssistant: true)
        }
        try shot("Spam incoming · dark", dark: true, essentials: ["answer", "decline"]) {
            CallScreen(call: Samples.ringingSpam, now: Samples.now, declineToAssistant: true)
        }
        try shot("Compact landscape spam incoming · light", size: Self.landscape, essentials: ["answer", "decline"]) {
            CallScreen(call: Samples.ringingSpam, now: Samples.now, declineToAssistant: true)
        }
        try shot("Spam assistant answered · light") { CallScreen(call: Samples.spamAssistantAnswered, now: Samples.now) }
        var connected = Samples.ringingSpam
        connected.phase = .connected
        connected.connectedAt = Samples.now.addingTimeInterval(-42)
        connected.routes = Samples.connected.routes
        connected.route = Samples.connected.route
        try shot("Spam in call · light", essentials: ["hang up"]) { CallScreen(call: connected, now: Samples.now) }
    }

    /// The hand-off to the assistant: Recents' bar opens the call's view (what is said, as a
    /// chat, and Pick up) in each state; the incoming screen's Decline line, the ended screens,
    /// a pick-up joining, and the Transcribe switch on the call screen and the keypad.
    func testAssistantHandoff() throws {
        let view = HomeNavigation(tab: .recents, recents: [.assistantCall("r9")])
        try shot("Assistant call · light", essentials: ["pick up"]) { home(view) }
        try shot("Assistant call · dark", dark: true, essentials: ["pick up"]) { home(view) }
        try shot("Assistant call busy · light", essentials: ["pick up"]) {
            home(view, live: Samples.liveCall(canPickUp: false, pickupError: "Another call is using the line."))
        }
        try shot("Assistant call connecting · light") { home(view, live: Samples.liveCall(.connecting, turns: 0)) }
        try shot("Assistant call put through · light") { home(view, live: Samples.liveCall(.screening)) }
        try shot("Assistant call elsewhere · dark", dark: true) { home(view, live: Samples.liveCall(.pickedUpElsewhere)) }
        try shot("Assistant call no transcript · light", essentials: ["pick up"]) { home(view, live: Samples.liveCall(turns: 0, transcriptMissing: true)) }
        try shot("Assistant call large text · light", essentials: ["pick up"]) { home(view).dynamicTypeSize(.accessibility2) }
        try shot("Unfolded assistant call · light", unfolded: true, essentials: ["pick up"]) {
            home(
                HomeNavigation(list: .recents, detail: [.assistantCall("r9")]), unfolded: true,
                recents: Samples.recents(names: Samples.contacts, assistant: true, assistantCall: Samples.assistantCall)
            )
        }
        for (label, size) in [("short", Self.short), ("landscape", Self.landscape)] {
            try shot("Compact \(label) assistant call · light", size: size, essentials: ["pick up"]) { home(view) }
        }

        try shot("Incoming decline to assistant · light", essentials: ["answer", "decline"]) {
            CallScreen(call: Samples.ringingContact, now: Samples.now, contactId: "sample-1", declineToAssistant: true)
        }
        try shot("Compact landscape incoming decline to assistant · light", size: Self.landscape, essentials: ["answer", "decline"]) {
            CallScreen(call: Samples.ringingContact, now: Samples.now, contactId: "sample-1", declineToAssistant: true)
        }
        try shot("Sent to the assistant · light") { CallScreen(call: Samples.sentToAssistant, now: Samples.now) }
        try shot("Picking up · dark", dark: true, essentials: ["hang up", "transcribe"]) {
            CallScreen(call: Samples.pickingUp, now: Samples.now, contactId: "sample-3", transcribe: .off)
        }
        try shot("Pick-up back · light") { CallScreen(call: Samples.pickupBack, now: Samples.now) }
        try shot("In call transcribe · dark", dark: true, essentials: ["hang up", "transcribe"]) {
            CallScreen(call: Samples.connected, now: Samples.now, transcribe: .locked)
        }
        try shot("In call transcribe off · light", essentials: ["hang up", "transcribe"]) {
            CallScreen(call: Samples.connectedSpeaker, now: Samples.now, contactId: "sample-1", transcribe: .off)
        }
        try shot("Compact landscape in call transcribe · dark", dark: true, size: Self.landscape, essentials: ["hang up", "transcribe"]) {
            CallScreen(call: Samples.connected, now: Samples.now, transcribe: .locked)
        }
        try shot("Keypad transcribe · light", essentials: ["status", "transcribe", "call"]) {
            home(HomeNavigation(tab: .keypad), keypad: Samples.keypadTranscribe)
        }
        try shot("Compact short keypad transcribe · light", size: Self.short, essentials: ["status", "quiet hours", "transcribe", "call"]) {
            home(HomeNavigation(tab: .keypad), keypad: KeypadState(input: "0201234567", quietHours: true, transcribe: false))
        }
    }

    /// The hand-off's review fixes: Transcribe on the app's own incoming screen, a Transcribe
    /// change Link didn't make, and an older Link's view without Pick up.
    func testAssistantHandoffFixes() throws {
        try shot("Incoming transcribe · light", essentials: ["answer", "decline", "transcribe"]) {
            CallScreen(call: Samples.ringingContact, now: Samples.now, contactId: "sample-1", transcribe: .on, declineToAssistant: true)
        }
        try shot("Incoming transcribe off · dark", dark: true, essentials: ["answer", "decline", "transcribe"]) {
            CallScreen(call: Samples.ringing, now: Samples.now, transcribe: .off, declineToAssistant: true)
        }
        try shot("Compact landscape incoming transcribe · light", size: Self.landscape, essentials: ["answer", "decline", "transcribe"]) {
            CallScreen(call: Samples.ringingContact, now: Samples.now, contactId: "sample-1", transcribe: .on, declineToAssistant: true)
        }
        try shot("Compact short incoming screened transcribe · light", size: Self.short, essentials: ["answer", "decline", "transcribe"]) {
            CallScreen(call: Samples.ringingScreened, now: Samples.now, transcribe: .on, declineToAssistant: true)
        }
        try shot("Calling transcribe before · light", essentials: ["hang up", "transcribe"]) {
            CallScreen(call: { var c = Samples.callingTranscribeNotOff; c.transcribeError = nil; return c }(), now: Samples.now, transcribe: .on)
        }
        try shot("Calling transcribe not off · light", essentials: ["hang up", "transcribe", "transcribe error"]) {
            CallScreen(call: Samples.callingTranscribeNotOff, now: Samples.now, transcribe: .on)
        }
        let view = HomeNavigation(tab: .recents, recents: [.assistantCall("r9")])
        try shot("Assistant call older link · light") {
            home(view, live: Samples.liveCall(turns: 0, transcriptMissing: true, pickUpOffered: false))
        }
    }

    /// The keypad while quiet hours apply: both chips above the number.
    static let quietKeypad = KeypadState(input: "0201234567", status: .ready, quietHours: true)

    /// Settings › Server address over Settings: typing a Tailscale address (the home address
    /// used before is offered), a failed check, and the confirmation after the key matched.
    func testServerAddress() throws {
        let settings = HomeNavigation(contacts: [.settings])
        try shot("Server address · light", wait: 1.5) {
            home(settings).sheet(isPresented: .constant(true)) { ServerAddressSheet(state: Samples.addressEdit) }
        }
        try shot("Server address error · dark", dark: true, wait: 1.5) {
            home(settings).sheet(isPresented: .constant(true)) {
                ServerAddressSheet(state: AddressChangeState(input: "100.101.102.103", error: AddressText.unreachable, previous: "10.42.0.66"))
            }
        }
        try shot("Server address confirm · light", wait: 1.5) {
            home(settings).sheet(isPresented: .constant(true)) { ServerAddressSheet(state: Samples.addressConfirm) }
        }
    }

    /// Settings after switching to the server's Tailscale address (made up).
    static let tailscaleSettings: SettingsUiState = {
        var s = Samples.settings
        s.serverHost = "100.101.102.103"
        s.serverKind = ServerAddress.Kind.tailscale.label
        return s
    }()

    func testInCall() throws {
        try shot("In call · dark", dark: true) {
            CallScreen(call: Samples.connected, now: Samples.now)
        }
        try shot("Tone pad · light", essentials: ["hang up"]) {
            CallScreen(call: Samples.connected, now: Samples.now, keypadOpen: true)
        }
    }

    /// Unfolded, the caller on the left of the hinge and the buttons on the right.
    func testCallsUnfolded() throws {
        try shot("Unfolded in call · dark", dark: true, unfolded: true, essentials: ["hang up"]) {
            CallScreen(call: Samples.connected, now: Samples.now)
        }
        try shot("Unfolded incoming · light", unfolded: true, essentials: ["answer", "decline"]) {
            CallScreen(call: Samples.ringingContact, now: Samples.now, contactId: "sample-1")
        }
        try shot("Unfolded tone pad · dark", dark: true, unfolded: true, essentials: ["hang up"]) {
            CallScreen(call: Samples.connected, now: Samples.now, keypadOpen: true)
        }
    }

    /// The leg is up but Link waits for the Pixel's audio: "Connecting…" with the buttons on. The
    /// same call without the wait shows its timer (what every call showed at that moment before).
    func testInCallWaitingForAudio() throws {
        try shot("In call waiting for audio · light", essentials: ["hang up"]) {
            CallScreen(call: Samples.connectedAudioPending, now: Samples.now)
        }
        var timer = Samples.connectedAudioPending
        timer.audioPending = false
        try shot("In call audio there · light", essentials: ["hang up"]) {
            CallScreen(call: timer, now: Samples.now)
        }
    }

    func testIncoming() throws {
        try shot("Incoming · light") {
            CallScreen(call: Samples.ringing, now: Samples.now)
        }
        try shot("Incoming contact · light") {
            CallScreen(call: Samples.ringingContact, now: Samples.now, contactId: "sample-1")
        }
    }

    /// Earpiece and speaker only: the audio button is a one-tap Speaker toggle (here on).
    func testSpeakerToggle() throws {
        try shot("In call speaker · light") {
            CallScreen(call: Samples.connectedSpeaker, now: Samples.now, contactId: "sample-1")
        }
    }

    func testMessages() throws {
        try shot("Messages · light") { home(HomeNavigation(tab: .messages)) }
        try shot("Messages · dark", dark: true) { home(HomeNavigation(tab: .messages)) }
    }

    /// "Delete conversation?" after a swipe on a conversation (the swipe's revealed button
    /// itself can't be drawn without a real swipe).
    func testDeleteConversation() throws {
        try shot("Messages delete conversation · light") { home(HomeNavigation(tab: .messages), confirmingPeer: Samples.smsPeer) }
        try shot("Messages delete conversation · dark", dark: true) { home(HomeNavigation(tab: .messages), confirmingPeer: Samples.smsPeer) }
        try shot("Messages delete conversation unfolded · light", unfolded: true) {
            home(HomeNavigation(tab: .messages, list: .messages), unfolded: true, confirmingPeer: Samples.smsPeer)
        }
    }

    func testConversationCheck() throws {
        var p = SMSPending(key: "sample", to: Samples.smsPeer, body: "Almost there", startedAt: Date(timeIntervalSince1970: 1796934600), state: .unsure)
        p.checkFailed = true
        p.lookupClosed = true
        let state = Samples.conversation(names: Samples.contacts, pending: [p])
        try shot("Conversation check · light") {
            home(HomeNavigation(tab: .messages, messages: [.conversation(Samples.smsPeer)]), conversation: state)
        }
    }

    func testConversation() throws {
        try shot("Conversation · light") { home(HomeNavigation(tab: .messages, messages: [.conversation(Samples.smsPeer)])) }
    }

    /// Texts go only through the Pixel: Messages while Link can't reach it (the composer stays
    /// on), and a conversation when the Pixel can't text at all (the composer is off).
    func testMessagesWithoutThePixel() throws {
        try shot("Messages Pixel unreachable · light") {
            home(HomeNavigation(tab: .messages), messages: Samples.messages(banner: SMSRules.banner(.unavailable, offline: false)))
        }
        try shot("Conversation Pixel can't text · light") {
            NavigationStack { ConversationScreen(state: Samples.conversation(composerOn: false, banner: SMSRules.banner(.unsupported, offline: false))) }
        }
    }

    func testNewMessage() throws {
        try shot("New message · light") {
            NavigationStack { NewMessageScreen(state: Samples.newMessage) }
        }
        try shot("New message suggestions · light") {
            NavigationStack { NewMessageScreen(state: Samples.newMessageSuggesting) }
        }
        try shot("New message suggestions · dark", dark: true) {
            NavigationStack { NewMessageScreen(state: Samples.newMessageSuggesting) }
        }
    }

    // MARK: WhatsApp (design B)

    /// Messages with WhatsApp: the teal WhatsApp lane and the blue Texts lane, each with its own
    /// count; WhatsApp not linked, paused, and search with each hit in its lane.
    func testWhatsAppLanes() throws {
        let messages = HomeNavigation(tab: .messages)
        try shot("WhatsApp lane · light") { home(messages, messages: Samples.whatsappMessages()) }
        try shot("WhatsApp lane · dark", dark: true) { home(messages, messages: Samples.whatsappMessages()) }
        try shot("WhatsApp lane texts · light") { home(messages, messages: Samples.whatsappMessages(lane: .texts)) }
        try shot("WhatsApp lane texts · dark", dark: true) { home(messages, messages: Samples.whatsappMessages(lane: .texts)) }
        try shot("WhatsApp lane not linked · light") { home(messages, messages: Samples.whatsappMessages(state: "unlinked")) }
        try shot("WhatsApp lane paused · dark", dark: true) { home(messages, messages: Samples.whatsappMessages(state: "paused")) }
        try shot("WhatsApp lane paused away · light") {
            home(messages, messages: Samples.whatsappMessages(state: "paused", resumeNote: PhonesRules.homeOnly))
        }
        try shot("WhatsApp lane offline · light") { home(messages, messages: Samples.whatsappMessages(state: "disconnected")) }
        // Link's WhatsApp service down (or a state this app doesn't know): the chats kept on the
        // phone, no Link WhatsApp; and with none kept, the card says so.
        try shot("WhatsApp lane unavailable · light") { home(messages, messages: Samples.whatsappMessages(state: "unavailable", kept: true)) }
        try shot("WhatsApp lane unavailable empty · dark", dark: true) { home(messages, messages: Samples.whatsappMessages(state: "unavailable")) }
        try shot("WhatsApp lane logged out · light") { home(messages, messages: Samples.whatsappMessages(state: "logged_out")) }
        try shot("WhatsApp search · light") { home(messages, messages: Samples.whatsappMessages(query: "an")) }
        try shot("WhatsApp lane first send · light") {
            home(messages, messages: Samples.whatsappMessages(firstSends: [Samples.whatsappFirstSend]))
        }
    }

    func testMessageLinksAndPhoto() throws {
        let chat = HomeNavigation(tab: .messages, list: .messages, detail: [.whatsappChat(Samples.waAnna)])
        var state = Samples.whatsappChat()
        state.items = [
            .bubble(WhatsAppBubble(id: "map", outgoing: true, text: "Meet at https://example.com/boat?", meta: .time("09:10"))),
            .bubble(WhatsAppBubble(id: "tickets", outgoing: false,
                text: "🛶 Here’s the link for our tickets. https://example.com/tickets/abc123-DEF456-ghi789?day=sunday&boat=2", meta: .time("09:12"))),
        ]
        try shot("WhatsApp links", unfolded: true) {
            home(chat, unfolded: true, messages: Samples.whatsappMessages(selectedChat: Samples.waAnna), whatsappChat: state)
        }

        var texts = Samples.whatsappTexts()
        texts.items.append(.bubble(SMSBubble(id: "url", outgoing: true, body: "Timetable: https://example.com/trains", status: "09:15")))
        try shot("Text links", dark: true) {
            home(HomeNavigation(tab: .messages, messages: [.conversation(Samples.annaNumber)]), conversation: texts)
        }

        try shot("Open photo", unfolded: true, wait: 1.5) {
            NavigationStack {
                WhatsAppChatScreen(state: Samples.whatsappChat(photos: true), viewing: Samples.whatsappAnnaPhotos[0].messageId)
            }
        }
        try shot("Photo controls", unfolded: true) {
            let boat = WhatsAppBubblePhoto(id: Samples.whatsappAnnaPhotos[0].messageId, state: .ready(Samples.sampleCanalPhoto))
            WhatsAppPhotoViewer(photo: boat, caption: "Route: https://example.com/boat", controlsVisible: true)
        }
    }

    /// Anna's WhatsApp chat: teal and grey bubbles, "From your primary phone", read ticks, the quick
    /// replies, the lane switch; paused with Resume and "Text Anna instead"; a send in doubt.
    func testWhatsAppChat() throws {
        let chat = HomeNavigation(tab: .messages, messages: [.whatsappChat(Samples.waAnna)])
        try shot("WhatsApp chat · light") { home(chat, messages: Samples.whatsappMessages()) }
        try shot("WhatsApp chat · dark", dark: true) { home(chat, messages: Samples.whatsappMessages()) }
        try shot("WhatsApp chat typing · light") { home(chat, whatsappChat: Samples.whatsappChat(typing: true)) }
        try shot("WhatsApp chat paused · light") {
            home(chat, whatsappChat: Samples.whatsappChat(state: "paused", draft: "Which side of the bridge?"))
        }
        try shot("WhatsApp chat paused · dark", dark: true) {
            home(chat, whatsappChat: Samples.whatsappChat(state: "paused", draft: "Which side of the bridge?"))
        }
        try shot("WhatsApp chat paused away · light") {
            home(chat, whatsappChat: Samples.whatsappChat(state: "paused", draft: "Which side of the bridge?", resumeNote: PhonesRules.homeOnly))
        }
        try shot("WhatsApp chat unavailable · light") {
            home(chat, whatsappChat: Samples.whatsappChat(state: "unavailable", draft: "Which side of the bridge?"))
        }
        try shot("WhatsApp chat not sure · light") {
            home(chat, whatsappChat: Samples.whatsappChat(state: "disconnected", pending: [Samples.whatsappUnsure]))
        }
        try shot("WhatsApp chat call · light", wait: 1.5) {
            NavigationStack { WhatsAppChatScreen(state: Samples.whatsappChat(), confirmingCall: true) }
        }
        try shot("WhatsApp group · light") {
            home(HomeNavigation(tab: .messages, messages: [.whatsappChat(Samples.waTexel)]), whatsappChat: Samples.whatsappGroup())
        }
        var history = Samples.whatsappGroup()
        history.items[0] = .retryOlder
        try shot("WhatsApp history · light") {
            home(HomeNavigation(tab: .messages, messages: [.whatsappChat(Samples.waTexel)]), whatsappChat: history)
        }
        try shot("WhatsApp chat gone · light") { home(chat, whatsappChat: Samples.whatsappChatGone()) }
        try shot("WhatsApp chat large text · light") {
            home(chat, whatsappChat: Samples.whatsappChat()).dynamicTypeSize(.accessibility1)
        }
    }

    /// Photos in Anna's chat (hers from the boat, one sent from here) with Link's reply
    /// suggestions; a photo still coming and one Link no longer has; the viewer, a deleted
    /// photo in it, and photos picked to send with their captions.
    func testWhatsAppPhotos() throws {
        let chat = HomeNavigation(tab: .messages, messages: [.whatsappChat(Samples.waAnna)])
        let photos = Samples.whatsappChat(suggestions: Samples.whatsappSuggestions, photos: true)
        try shot("WhatsApp chat photos · light") { home(chat, whatsappChat: photos) }
        try shot("WhatsApp chat photos · dark", dark: true) { home(chat, whatsappChat: photos) }
        try shot("WhatsApp chat photo loading · light") { home(chat, whatsappChat: Samples.whatsappChat(photos: true, photoState: .loading)) }
        try shot("WhatsApp chat photo gone · light") { home(chat, whatsappChat: Samples.whatsappChat(photos: true, photoState: .gone)) }
        try shot("WhatsApp chat photo failed · dark", dark: true) {
            home(chat, whatsappChat: Samples.whatsappChat(photos: true, photoState: .failed))
        }
        let boat = WhatsAppBubblePhoto(id: Samples.whatsappAnnaPhotos[0].messageId, state: .ready(Samples.sampleCanalPhoto))
        try shot("WhatsApp photo viewer · dark", dark: true, wait: 1.2) { WhatsAppPhotoViewer(photo: boat, caption: Samples.whatsappAnnaPhotos[0].text, controlsVisible: true) }
        try shot("WhatsApp photo viewer · light", wait: 1.2) { WhatsAppPhotoViewer(photo: boat, caption: Samples.whatsappAnnaPhotos[0].text, controlsVisible: true) }
        try shot("WhatsApp photo deleted · dark", dark: true) { WhatsAppPhotoViewer(photo: nil) }
        try shot("WhatsApp send photos · light") { WhatsAppSendPhotosSheet(to: "Anna de Vries", drafts: Samples.whatsappPicked) }
        try shot("WhatsApp send photos · dark", dark: true) { WhatsAppSendPhotosSheet(to: "Anna de Vries", drafts: Samples.whatsappPicked) }
        try shot("WhatsApp chat large text photos · light") {
            home(chat, whatsappChat: photos).dynamicTypeSize(.accessibility1)
        }
    }

    /// The same person's texts beside WhatsApp, and a WhatsApp draft moved there (unsent).
    func testWhatsAppTexts() throws {
        let texts = HomeNavigation(tab: .messages, messages: [.conversation(Samples.annaNumber)])
        try shot("WhatsApp texts with Anna · light") { home(texts, conversation: Samples.whatsappTexts()) }
        try shot("WhatsApp texts with Anna · dark", dark: true) { home(texts, conversation: Samples.whatsappTexts()) }
        try shot("WhatsApp draft moved to texts · light") { home(texts, conversation: Samples.whatsappTexts(moved: true)) }
    }

    func testWhatsAppNewMessage() throws {
        try shot("WhatsApp new message · light") { NavigationStack { WhatsAppNewScreen(state: Samples.whatsappNew()) } }
        try shot("WhatsApp new message · dark", dark: true) { NavigationStack { WhatsAppNewScreen(state: Samples.whatsappNew()) } }
        try shot("WhatsApp new not on WhatsApp · light") {
            NavigationStack { WhatsAppNewScreen(state: Samples.whatsappNew(lookup: .notOnWhatsApp)) }
        }
        try shot("WhatsApp new not linked · light") {
            NavigationStack { WhatsAppNewScreen(state: Samples.whatsappNew(lookup: nil, state: "unlinked")) }
        }
        try shot("WhatsApp new not linked · dark", dark: true) {
            NavigationStack { WhatsAppNewScreen(state: Samples.whatsappNew(lookup: nil, state: "unlinked")) }
        }
        try shot("WhatsApp new unavailable · light") {
            NavigationStack { WhatsAppNewScreen(state: Samples.whatsappNew(lookup: nil, state: "unavailable")) }
        }
        try shot("WhatsApp new in doubt · light") {
            NavigationStack { WhatsAppNewScreen(state: Samples.whatsappNew(state: "disconnected", sends: [Samples.whatsappFirstSend])) }
        }
        var lanes = Samples.newMessage
        lanes.lanes = true
        try shot("New message lanes · light") { NavigationStack { NewMessageScreen(state: lanes) } }
    }

    /// Settings › WhatsApp: linked, paused, not linked, the QR code (a dummy) and the same
    /// screen with Link in the background, unlink's confirmation, away from home.
    func testWhatsAppSettings() throws {
        let tall = CGSize(width: 466, height: 1100)
        let taller = CGSize(width: 466, height: 1500)
        func page(_ state: WhatsAppSettingsUiState, hidden: Bool = false) -> some View {
            NavigationStack { WhatsAppSettingsScreen(state: state, hidden: hidden) }
        }
        try shot("WhatsApp settings whole · light", size: taller) { page(Samples.whatsappSettings()) }
        func preferences(enabled: Bool, asking: Bool = false, askAgain: Bool = false) -> some View {
            var state = Self.fullSettings
            state.whatsappReplies = enabled
            state.whatsappRepliesAskAgain = askAgain
            return NavigationStack {
                SettingsPageScreen(page: .app, state: state, askingSuggestions: asking)
            }
        }
        try shot("WhatsApp settings suggestions on · dark", dark: true, size: taller) { preferences(enabled: true) }
        try shot("WhatsApp settings suggestions ask · light", wait: 1.5) { preferences(enabled: false, asking: true) }
        // Turned on while they went to Google Gemini: off until agreed to again for OpenAI.
        try shot("WhatsApp settings suggestions ask again · light", size: taller) { preferences(enabled: false, askAgain: true) }
        try shot("WhatsApp settings · light", size: tall) { page(Samples.whatsappSettings()) }
        try shot("WhatsApp settings · dark", dark: true, size: tall) { page(Samples.whatsappSettings()) }
        try shot("WhatsApp settings paused · light", size: tall) { page(Samples.whatsappSettings("paused")) }
        try shot("WhatsApp settings not linked · light") { page(Samples.whatsappSettings("unlinked")) }
        try shot("WhatsApp settings not linked · dark", dark: true) { page(Samples.whatsappSettings("unlinked")) }
        // No Link WhatsApp where Link can't link: its WhatsApp unavailable, or another
        // account's link held on Link (it refused a code).
        try shot("WhatsApp settings unavailable · dark", dark: true) { page(Samples.whatsappSettings("unavailable")) }
        try shot("WhatsApp settings another account · light") {
            page(Samples.whatsappSettings("account_mismatch", mismatchHeld: true))
        }
        try shot("WhatsApp settings logged out · light") { page(Samples.whatsappSettings("logged_out")) }
        let linking = Samples.whatsappSettings("linking", linking: true, code: Samples.dummyLinkCode)
        try shot("WhatsApp settings QR code · light", size: tall) { page(linking) }
        try shot("WhatsApp settings QR code hidden · light", size: tall) { page(linking, hidden: true) }
        try shot("WhatsApp settings unlink · light", size: tall, wait: 1.5) { page(Samples.whatsappSettings(unlinkAsked: true)) }
        try shot("WhatsApp settings unlinked · light") {
            page(Samples.whatsappSettings("unlinked", toast: WhatsAppText.unlinked))
        }
        try shot("WhatsApp settings away · light", size: tall) { page(Samples.whatsappSettings(error: WhatsAppText.homeOnly)) }
        try shot("Settings with WhatsApp · light", size: CGSize(width: 466, height: 1500)) {
            home(HomeNavigation(contacts: [.settings]), settings: Samples.settingsWithWhatsApp())
        }
        try shot("Settings with WhatsApp paused · dark", dark: true, size: CGSize(width: 466, height: 1500)) {
            home(HomeNavigation(contacts: [.settings]), settings: Samples.settingsWithWhatsApp("paused"))
        }
    }

    /// Unfolded: the lanes on the left with Anna's chat picked, her chat on the right; her
    /// texts on the right; Settings › WhatsApp on the right.
    func testWhatsAppUnfolded() throws {
        let chat = HomeNavigation(tab: .messages, list: .messages, detail: [.whatsappChat(Samples.waAnna)])
        try shot("Unfolded WhatsApp · light", unfolded: true) {
            home(chat, unfolded: true, messages: Samples.whatsappMessages(selectedChat: Samples.waAnna))
        }
        try shot("Unfolded WhatsApp · dark", dark: true, unfolded: true) {
            home(chat, unfolded: true, messages: Samples.whatsappMessages(selectedChat: Samples.waAnna))
        }
        try shot("Unfolded WhatsApp paused · light", unfolded: true) {
            home(
                chat, unfolded: true, messages: Samples.whatsappMessages(state: "paused", selectedChat: Samples.waAnna),
                whatsappChat: Samples.whatsappChat(state: "paused", draft: "Which side of the bridge?")
            )
        }
        try shot("Unfolded WhatsApp texts · light", unfolded: true) {
            home(
                HomeNavigation(tab: .messages, list: .messages, detail: [.conversation(Samples.annaNumber)]), unfolded: true,
                messages: Samples.whatsappMessages(lane: .texts, selectedPeer: Samples.annaNumber), conversation: Samples.whatsappTexts()
            )
        }
        try shot("Unfolded WhatsApp search · light", unfolded: true) {
            home(
                HomeNavigation(tab: .messages, list: .messages, detail: [.whatsappChat(Samples.waAnna)]), unfolded: true,
                messages: Samples.whatsappMessages(selectedChat: Samples.waAnna, query: "an")
            )
        }
        try shot("Unfolded WhatsApp settings · light", unfolded: true) {
            home(
                HomeNavigation(tab: .messages, list: .messages, detail: [.whatsappSettings]), unfolded: true,
                messages: Samples.whatsappMessages()
            )
        }
    }

    // MARK: Short screens

    /// The essentials of every main screen fit a small iPhone and a phone on its side
    /// (compact height): keypad, Contacts, a person, the call screens.
    func testShortScreens() throws {
        let keypad = ["status", "call"]
        for (label, size) in [("short", Self.short), ("landscape", Self.landscape)] {
            try shot("Compact \(label) keypad · light", size: size, essentials: keypad) {
                home(HomeNavigation(tab: .keypad), keypad: KeypadState())
            }
            try shot("Compact \(label) keypad number · light", size: size, essentials: keypad) {
                home(HomeNavigation(tab: .keypad), keypad: Samples.keypad(input: "0698765432"))
            }
            try shot("Compact \(label) keypad suggestions · dark", dark: true, size: size, essentials: keypad) {
                home(HomeNavigation(tab: .keypad), keypad: Samples.keypadSuggesting)
            }
            try shot("Compact \(label) contacts · light", size: size) { home(HomeNavigation()) }
            try shot("Compact \(label) person · light", size: size) { home(HomeNavigation(contacts: [.person(Samples.sanne)])) }
            try shot("Compact \(label) in call · dark", dark: true, size: size, essentials: ["hang up"]) {
                CallScreen(call: Samples.connected, now: Samples.now)
            }
            try shot("Compact \(label) tone pad · dark", dark: true, size: size, essentials: ["hang up"]) {
                CallScreen(call: Samples.connected, now: Samples.now, keypadOpen: true)
            }
            try shot("Compact \(label) incoming · light", size: size, essentials: ["answer", "decline"]) {
                CallScreen(call: Samples.ringingContact, now: Samples.now, contactId: "sample-1")
            }
        }
    }

    // MARK: Unfolded

    func testUnfolded() throws {
        try shot("Unfolded · light", unfolded: true) { home(HomeNavigation(), unfolded: true) }
        try shot("Unfolded · dark", dark: true, unfolded: true) { home(HomeNavigation(), unfolded: true) }
        let person = HomeNavigation(detail: [.person(Samples.sanne)])
        try shot("Unfolded person · light", unfolded: true) { home(person, unfolded: true, contacts: Samples.contactsState(selectedId: "sample-1")) }
        try shot("Unfolded person · dark", dark: true, unfolded: true) {
            home(person, unfolded: true, contacts: Samples.contactsState(selectedId: "sample-1"))
        }
        try shot("Unfolded keypad suggestions · light", unfolded: true) {
            home(HomeNavigation(list: .recents), unfolded: true, keypad: Samples.keypadSuggesting)
        }
        try shot("Unfolded settings · light", unfolded: true) { home(HomeNavigation(detail: [.settings]), unfolded: true) }
        try shot("Unfolded all calls and texts · light", unfolded: true) {
            home(HomeNavigation(detail: [.person(Samples.sanne), .history(Samples.sanne)]), unfolded: true)
        }
    }

    func testRecentsUnfolded() throws {
        try shot("Recents unfolded · light", unfolded: true) {
            home(HomeNavigation(tab: .recents, list: .recents), unfolded: true, keypad: KeypadState(input: "0201234567"))
        }
        try shot("Recents unfolded person · dark", dark: true, unfolded: true) {
            home(HomeNavigation(tab: .recents, list: .recents, detail: [.person(Samples.stranger)]), unfolded: true)
        }
    }

    func testMessagesUnfolded() throws {
        let open = HomeNavigation(tab: .messages, list: .messages, detail: [.conversation(Samples.smsPeer)])
        try shot("Messages unfolded · light", unfolded: true) { home(open, unfolded: true) }
        try shot("Messages unfolded · dark", dark: true, unfolded: true) { home(open, unfolded: true) }
        try shot("New message unfolded · light", unfolded: true) {
            home(HomeNavigation(tab: .messages, list: .messages, detail: [.newMessage]), unfolded: true)
        }
    }

    // MARK: - Helpers

    /// The home with sample data, as the root builds it: an opened folded row in Recents
    /// folded; unfolded, the first missed call picked and its number on the keypad, or the
    /// conversation open. Settings has its Status and Quiet hours rows; `signal`: the Pixel's
    /// bars.
    private func home(
        _ nav: HomeNavigation, unfolded: Bool = false, contacts: ContactsUiState = Samples.contactsState(),
        keypad: KeypadState = Samples.keypad, recents: RecentsUiState? = nil, messages: MessagesUiState? = nil,
        confirmingPeer: String? = nil, settings: SettingsUiState = Samples.settings, signal: StatusRules.Bars? = nil,
        status: StatusUiState = Samples.statusState(), quietHours: QuietHoursUiState = Samples.quietHours(),
        phones: PhonesUiState = Samples.phones(), transcript: TranscriptUiState = Samples.transcriptState(),
        vocabulary: VocabularyUiState = Samples.vocabulary,
        live: AssistantCallUiState = Samples.liveCall(), thisPixel: ThisPixelUiState = Samples.thisPixel(),
        linkAI: LinkAIUiState = Samples.linkAI(), conversation: ConversationUiState? = nil,
        whatsappChat: WhatsAppChatUiState = Samples.whatsappChat(), whatsappNew: WhatsAppNewUiState = Samples.whatsappNew(),
        whatsappSettings: WhatsAppSettingsUiState = Samples.whatsappSettings(), settingsQuery: String = ""
    ) -> some View {
        let names = Samples.contacts
        var peer: String?
        if case .conversation(let p)? = nav.detail.first { peer = p }
        let recentsState = recents ?? (unfolded ? Samples.recents(selectedId: "a1", names: names) : Samples.recents(expandedId: "b1", names: names))
        let messagesState = messages ?? Samples.messages(selectedPeer: unfolded ? peer : nil, names: names)
        // Design B: the tab's count is both lanes' together.
        let unread = Samples.smsUnread + (messagesState.whatsapp?.unread ?? 0)
        return HomeScreen(nav: .constant(nav), unseenMissed: recentsState.unseenMissed, unreadMessages: unread, signal: signal) {
            ContactsScreen(state: contacts)
        } recents: {
            RecentsScreen(state: recentsState)
        } keypad: {
            KeypadScreen(state: keypad)
        } messages: {
            MessagesScreen(state: messagesState, confirmingPeer: confirmingPeer)
        } destination: { route in
            switch route {
            case .person(let ref):
                PersonScreen(state: Samples.person(ref))
            case .history(let ref):
                PersonHistoryScreen(title: Samples.person(ref).info.title, items: Samples.person(ref).info.timeline)
            case .conversation(let peer):
                ConversationScreen(state: conversation ?? Samples.conversation(peer: peer, names: names), onTitle: {})
            case .newMessage:
                NewMessageScreen(state: Samples.newMessageSuggesting)
            case .settings:
                SettingsScreen(state: settings, onStatus: {}, selected: unfolded ? Self.selected(nav) : nil, query: settingsQuery)
            case .status:
                StatusScreen(state: status)
            case .quietHours:
                QuietHoursScreen(state: quietHours)
            case .phones:
                PhonesScreen(state: phones)
            case .vocabulary:
                VocabularyScreen(state: vocabulary)
            case .thisPixel:
                ThisPixelScreen(state: thisPixel)
            case .linkAI:
                LinkAIScreen(state: linkAI)
            case .transcript:
                TranscriptScreen(state: transcript)
            case .assistantCall:
                AssistantCallScreen(state: live)
            case .whatsappChat:
                WhatsAppChatScreen(state: whatsappChat)
            case .whatsappNew:
                WhatsAppNewScreen(state: whatsappNew)
            case .whatsappSettings:
                WhatsAppSettingsScreen(state: whatsappSettings)
            case .settingsPage(let page):
                SettingsPageScreen(page: page, state: settings)
            }
        }
    }

    /// `size`: a small iPhone's window instead of the iPhone Duo's (landscape gets a compact
    /// height, as on a phone on its side). `essentials`: controls (`probe` names) that must
    /// be whole inside the window's safe area. Sanne and Bram have made-up photos. `wait`:
    /// seconds to settle (longer for a sheet presented over the screen).
    private func shot<V: View>(
        _ name: String, dark: Bool = false, unfolded: Bool = false, size custom: CGSize? = nil, essentials: [String] = [],
        wait: TimeInterval = 0.8, @ViewBuilder _ view: () -> V
    ) throws {
        let size = custom ?? (unfolded ? Self.unfolded : Self.folded)
        let frames = ProbeFrames()
        let host = UIHostingController(rootView: view()
            .environment(\.foldSplit, unfolded)
            .environment(\.contactPhotos, Samples.photos())
            .environment(\.layoutProbe) { name, frame in frames.all[name] = frame })
        host.traitOverrides.horizontalSizeClass = unfolded ? .regular : .compact
        if size.width > size.height && !unfolded { host.traitOverrides.verticalSizeClass = .compact }
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first, "no window scene")
        let window = UIWindow(windowScene: scene)
        window.frame = CGRect(origin: .zero, size: size)
        window.overrideUserInterfaceStyle = dark ? .dark : .light
        window.windowLevel = .alert + 1
        window.rootViewController = host
        window.makeKeyAndVisible()
        defer {
            host.presentedViewController?.dismiss(animated: false)
            window.isHidden = true
            window.rootViewController = nil
        }
        // Lists, tab bars and pickers settle over a few frames.
        RunLoop.main.run(until: Date().addingTimeInterval(wait))

        let format = UIGraphicsImageRendererFormat()
        format.scale = 3
        format.opaque = true
        let image = UIGraphicsImageRenderer(bounds: window.bounds, format: format).image { _ in
            _ = window.drawHierarchy(in: window.bounds, afterScreenUpdates: true)
        }
        XCTAssertGreaterThan(Self.colours(image), 4, "\(name) looks blank")
        let visible = window.bounds.inset(by: window.safeAreaInsets)
        for essential in essentials {
            guard let frame = frames.all[essential] else {
                XCTFail("\(name): no \(essential) on screen")
                continue
            }
            XCTAssertTrue(visible.insetBy(dx: -0.5, dy: -0.5).contains(frame), "\(name): \(essential) at \(frame) is outside \(visible)")
        }

        guard let dir = ProcessInfo.processInfo.environment["LINK_SHOTS"], !dir.isEmpty else { return }
        let data = try XCTUnwrap(image.pngData())
        try data.write(to: URL(fileURLWithPath: dir).appendingPathComponent("\(name).png"))
    }

    /// How many different colours a grid of points across the image has.
    private static func colours(_ image: UIImage) -> Int {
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

/// Where the screens' essential controls were drawn (`layoutProbe`).
@MainActor
private final class ProbeFrames {
    var all: [String: CGRect] = [:]
}
