import Foundation
import LinkKit
import os

/// Link's log lines, through os.Logger (subsystem `nl.digitalpals.link`).
///
/// Interpolated values are private by default: outside a debugger they show as
/// `<private>`. Nothing logged here carries a phone number (only `Redact.number`), an API
/// token, a SIP password, an enrollment code, a join token or a push token. Call ids and
/// device ids are fine (contract section 8).
enum Log {
    static let subsystem = "nl.digitalpals.link"

    static let app = Logger(subsystem: subsystem, category: "app")
    static let call = Logger(subsystem: subsystem, category: "call")
    static let sip = Logger(subsystem: subsystem, category: "sip")
    static let push = Logger(subsystem: subsystem, category: "push")
    static let net = Logger(subsystem: subsystem, category: "net")
    static let store = Logger(subsystem: subsystem, category: "store")
    private static let engine = Logger(subsystem: subsystem, category: "engine")

    /// LinkKit's logger (the model and the call engine).
    static let linkKit: LinkLogger = { message in
        engine.log("\(message, privacy: .private)")
    }
}
