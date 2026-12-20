import Foundation

/// Who a setting changes: this iPhone alone, every phone on Link, the paired Pixel, or the
/// Link server. Each Settings page says it before anything is changed (the unified Settings
/// design, `docs/design/unified-settings/`).
public enum SettingsScope: String, Sendable, Hashable, CaseIterable {
    case thisPhone, allPhones, pixel, server

    /// The chip at the top of a page.
    public var label: String {
        switch self {
        case .thisPhone: "This iPhone"
        case .allPhones: "All phones"
        case .pixel: "Pixel"
        case .server: "Server"
        }
    }

    /// The line under a page whose changes reach the other phones; nil for this iPhone's own.
    public var notice: String? {
        switch self {
        case .thisPhone: nil
        case .allPhones: "Changes apply to every phone on Link. The other phones get them the next time they ask Link."
        case .pixel: "Changes apply to the Pixel, so to calls and texts on every phone."
        case .server: "The Link server serves every phone."
        }
    }
}

/// The directory's three groups, in order.
public enum SettingsGroup: String, Sendable, Hashable, CaseIterable {
    case thisPhone, allPhones, devices

    public var title: String {
        switch self {
        case .thisPhone: "This phone"
        case .allPhones: "All phones"
        case .devices: "Devices & server"
        }
    }

    /// The small words beside the title; `This phone`'s is the phone's own name.
    public func aside(deviceName: String) -> String {
        switch self {
        case .thisPhone: deviceName
        case .allPhones: "Shared via Link"
        case .devices: ""
        }
    }
}

/// One link in Settings' directory: the page it opens, where it is listed, what it changes,
/// and the words search finds it by.
public enum SettingsPage: String, Sendable, Hashable, CaseIterable {
    case connection, ringing, app
    case quietHours, assistant, transcripts, linkAI, whatsapp
    case phones, pixel, server

    public var title: String {
        switch self {
        case .connection: "Connection"
        case .ringing: "Ringing & alerts"
        case .app: "App preferences"
        case .quietHours: "Quiet hours"
        case .assistant: "Assistant"
        case .transcripts: "Transcripts"
        case .linkAI: "Link AI"
        case .whatsapp: "WhatsApp account"
        case .phones: "Manage phones"
        case .pixel: "Pixel Gateway"
        case .server: "Link server"
        }
    }

    public var group: SettingsGroup {
        switch self {
        case .connection, .ringing, .app: .thisPhone
        case .quietHours, .assistant, .transcripts, .linkAI, .whatsapp: .allPhones
        case .phones, .pixel, .server: .devices
        }
    }

    /// Who a change on the page reaches.
    public var scope: SettingsScope {
        switch self {
        case .connection, .ringing, .app: .thisPhone
        case .quietHours, .assistant, .transcripts, .linkAI, .whatsapp, .phones: .allPhones
        case .pixel: .pixel
        case .server: .server
        }
    }

    /// The page opens only after the phone's own check (Face ID or the passcode).
    public var locked: Bool { self == .whatsapp || self == .phones }

    /// What is on the page, shown under the title while searching.
    public var hint: String {
        switch self {
        case .connection: "Server address, connection check"
        case .ringing: "Incoming calls, alerts, Decline"
        case .app: "Contacts, WhatsApp replies, version, sign out"
        case .quietHours: "Schedule, the assistant at night"
        case .assistant: "Missed calls, spam, answer delay"
        case .transcripts: "Transcribing, vocabulary"
        case .linkAI: "Call rules, retention, cost"
        case .whatsapp: "Link, pause or unlink"
        case .phones: "Add, rename or remove"
        case .pixel: "Battery care, managed settings"
        case .server: "Health of the line, Pixel and server"
        }
    }

    /// More words search finds the page by.
    var keywords: String {
        switch self {
        case .connection: "server address home network tailscale check connection reachable sip calling key"
        case .ringing: "ring ringing push notifications incoming calls texts line alerts decline assistant callkit"
        case .app: "contacts names permissions whatsapp reply suggestions smart replies about version licences licenses account device id sign out"
        case .quietHours: "ringing schedule night do not disturb sleep silent from until"
        case .assistant: "receptionist voice missed calls spam answer after delay night quiet hours"
        case .transcripts: "record transcribe transcription vocabulary words spelling summaries notes"
        case .linkAI: "known numbers rules favourites retention keep costs budget openai ai"
        case .whatsapp: "pair link pause unlink messages read receipts qr"
        case .phones: "add rename disable enable remove pair pin iphone fold devices code"
        case .pixel: "gateway charging battery care limit silence managed android pixel"
        case .server: "status health line signal asterisk server activity"
        }
    }
}

/// Settings' directory: the pages there are, in their groups, and search over them.
public enum SettingsDirectory {
    public struct Section: Sendable, Equatable {
        public var group: SettingsGroup
        public var pages: [SettingsPage]

        public init(group: SettingsGroup, pages: [SettingsPage]) {
            self.group = group
            self.pages = pages
        }
    }

    public static let searchPrompt = "Search settings"
    public static let noResults = "No settings found"

    /// The groups with their pages that `available` holds and every word of `query` matches,
    /// in the directory's order. Empty groups are left out.
    public static func sections(_ available: Set<SettingsPage>, query: String = "") -> [Section] {
        let words = SearchFold.fold(query).split(whereSeparator: \.isWhitespace).map(String.init)
        return SettingsGroup.allCases.compactMap { group in
            let pages = SettingsPage.allCases.filter { page in
                page.group == group && available.contains(page) && matches(page, words)
            }
            return pages.isEmpty ? nil : Section(group: group, pages: pages)
        }
    }

    /// The page a two-pane Settings opens beside the directory: Quiet hours, as the design,
    /// else the first there is.
    public static func firstPage(_ available: Set<SettingsPage>) -> SettingsPage? {
        if available.contains(.quietHours) { return .quietHours }
        return SettingsPage.allCases.first { available.contains($0) }
    }

    static func matches(_ page: SettingsPage, _ words: [String]) -> Bool {
        let text = SearchFold.fold([page.title, page.hint, page.keywords, page.group.title].joined(separator: " "))
        return words.allSatisfy { text.contains($0) }
    }
}
