import Foundation

/// Conversation search in Recents (`POST /v1/history/search`): the query's rules and the words
/// the section shows. The query is what was said: it never goes into a log.
public enum ConversationSearchRules {
    public static let maxChars = 120
    /// Typing pauses this long before a search goes out.
    public static let debounce: TimeInterval = 0.35

    public enum Query: Sendable, Equatable {
        case empty
        case tooLong
        case ok(String)
    }

    /// The query trimmed, as Link takes it: 1 to 120 characters (Unicode scalars, as the
    /// server counts runes).
    public static func query(_ raw: String) -> Query {
        let t = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if t.isEmpty { return .empty }
        return t.unicodeScalars.count > maxChars ? .tooLong : .ok(t)
    }

    public static let section = "Conversations"
    public static let footer = "What was said in calls with a transcript or a message from the assistant."
    public static let searching = "Searching conversations…"
    public static let tooLong = "Search conversations for up to 120 characters."
    public static let showMore = "Show more"
    public static let tryAgain = "Try again"
    public static let unreachable = "Can't reach the Link server to search conversations."
    public static let serverProblem = "The Link server had a problem searching. Try again."
    public static let refused = "Link couldn't search for that."
    public static func none(_ q: String) -> String { "No conversations mention “\(q)”" }
}
