import XCTest
@testable import LinkKit

/// Settings' directory (the unified Settings design): its groups, each page's scope, the
/// locked pages, and search.
final class SettingsDirectoryTests: XCTestCase {
    private let all = Set(SettingsPage.allCases)

    func testGroupsInTheDesignsOrder() {
        let sections = SettingsDirectory.sections(all)
        XCTAssertEqual(sections.map(\.group), [.thisPhone, .allPhones, .devices])
        XCTAssertEqual(sections.map(\.pages), [
            [.connection, .ringing, .app],
            [.quietHours, .assistant, .transcripts, .linkAI, .whatsapp],
            [.phones, .pixel, .server],
        ])
        XCTAssertEqual(sections.map(\.group.title), ["This phone", "All phones", "Devices & server"])
        XCTAssertEqual(SettingsGroup.thisPhone.aside(deviceName: "iPhone Duo"), "iPhone Duo")
        XCTAssertEqual(SettingsGroup.allPhones.aside(deviceName: "iPhone Duo"), "Shared via Link")
    }

    /// Every page says who a change reaches; this phone's own pages have no notice.
    func testScopes() {
        for page in SettingsPage.allCases {
            switch page.group {
            case .thisPhone:
                XCTAssertEqual(page.scope, .thisPhone, page.title)
                XCTAssertNil(page.scope.notice)
            case .allPhones:
                XCTAssertEqual(page.scope, .allPhones, page.title)
            case .devices:
                XCTAssertNotEqual(page.scope, .thisPhone, page.title)
            }
            XCTAssertFalse(page.hint.isEmpty)
        }
        XCTAssertEqual(SettingsPage.phones.scope.label, "All phones")
        XCTAssertEqual(SettingsPage.pixel.scope.label, "Pixel")
        XCTAssertEqual(SettingsPage.server.scope.label, "Server")
        XCTAssertEqual(SettingsPage.connection.scope.label, "This iPhone")
        XCTAssertNotNil(SettingsScope.allPhones.notice)
    }

    /// Only WhatsApp and Phones sit behind the phone's own check.
    func testLocked() {
        XCTAssertEqual(SettingsPage.allCases.filter(\.locked), [.whatsapp, .phones])
    }

    /// Pages Link doesn't have (an older Link, no Pixel) aren't listed, and a group without
    /// any goes.
    func testOnlyAvailablePages() {
        let sections = SettingsDirectory.sections([.connection, .ringing, .app, .quietHours])
        XCTAssertEqual(sections.map(\.group), [.thisPhone, .allPhones])
        XCTAssertEqual(sections.last?.pages, [.quietHours])
    }

    func testSearch() {
        func found(_ query: String) -> [SettingsPage] {
            SettingsDirectory.sections(all, query: query).flatMap(\.pages)
        }
        XCTAssertEqual(found(""), SettingsPage.allCases)
        XCTAssertEqual(found("   "), SettingsPage.allCases)
        XCTAssertEqual(found("tailscale"), [.connection])
        XCTAssertEqual(found("QUIET"), [.quietHours, .assistant])
        XCTAssertEqual(found("battery"), [.pixel])
        XCTAssertEqual(found("sign out"), [.app])
        XCTAssertEqual(found("vocabulary"), [.transcripts])
        XCTAssertEqual(found("reply suggestions"), [.app])
        XCTAssertEqual(found("unlink"), [.whatsapp])
        XCTAssertEqual(found("rename"), [.phones])
        XCTAssertEqual(found("licences"), [.app])
        XCTAssertEqual(found("spam"), [.assistant])
        // Every word must match, in any order, with accents folded.
        XCTAssertEqual(found("address server"), [.connection])
        XCTAssertEqual(found("sérver address"), [.connection])
        XCTAssertEqual(found("zzz"), [])
        XCTAssertEqual(SettingsDirectory.sections(all, query: "zzz"), [])
        // A group's title finds its pages.
        XCTAssertEqual(found("devices"), [.phones, .pixel, .server])
    }

    func testFirstPage() {
        XCTAssertEqual(SettingsDirectory.firstPage(all), .quietHours)
        XCTAssertEqual(SettingsDirectory.firstPage([.app, .connection]), .connection)
        XCTAssertNil(SettingsDirectory.firstPage([]))
    }
}
