import Foundation

/// Suspected spam (contract 4.19, docs/call-service-api.md): Google Phone on the Pixel labels an
/// incoming call, Link Gateway tells Link which call it is, and Link marks the call and, while it
/// still rings, sends it to the assistant (Settings › Assistant, on by default). Every word the
/// app shows about it, the same as Android's. The label is an addition: the caller's name or
/// number always shows with it, never replaced by it.
public enum SpamRules {
    /// The setting's field in the `receptionist` group.
    public static let field = "receptionist.spam_to_assistant"

    /// Next to the caller wherever the call shows: the call screens, the call with the
    /// assistant, Recents.
    public static let label = "Suspected spam"

    // MARK: Settings › Assistant

    public static let switchTitle = "Suspected spam goes to the assistant"
    /// Favourites and calls whose Link AI rule is Ring only are never sent for the label alone
    /// (contract 4.19); they ring with the label.
    public static let switchLine = "Google Phone on the Pixel flags the call. Favourites and Ring only calls still ring."

    // MARK: The `assistant.answered` push of a labelled call (contract 5.7)

    /// contract.SpamAnsweringAlertTitle and SpamAnsweringAlertBody: the server's fixed text, which
    /// iOS shows itself; never the name or the number.
    public static let alertTitle = "Suspected spam call"
    public static let alertBody = "The assistant is answering it. Open Link to follow it or pick up."

    // MARK: CallKit's screen

    /// Before the caller on CallKit's one line.
    static let systemPrefix = "\(label) · "

    /// Room for the caller after the label within `ReceptionistRules.screenedCallerMax`.
    public static var systemRoom: Int { ReceptionistRules.screenedCallerMax - systemPrefix.count }

    /// CallKit has one line for the caller: "Suspected spam · Anna de Vries", the label first so
    /// that a long name can't push it out of sight, within `ReceptionistRules.screenedCallerMax`
    /// characters. A name (`isName`) longer than the room left is cut at a word with "…"; a
    /// number (and "Withheld number", "Unknown number") is never cut. A screened ring's reason
    /// follows only when it fits whole: "Suspected spam · Jan de Vries · Offerte".
    public static func systemCaller(_ who: String, isName: Bool, reason: String? = nil) -> String {
        if let reason = reason.flatMap(ReceptionistRules.nonBlank) {
            let whole = "\(who) · " + reason.split(whereSeparator: \.isNewline).joined(separator: " ")
            if whole.count <= systemRoom { return systemPrefix + whole }
        }
        return systemPrefix + (isName ? ReceptionistRules.shortened(who, to: systemRoom) : who)
    }
}
