import Foundation

/// What checking the server's addresses found (contract 3.1, "Choosing").
public enum ServerChoice: Sendable, Equatable {
    /// The first address in the order that answered.
    case answered(String)
    /// No address answered: the one in use stays.
    case noneAnswered
    /// This address presented another key: the search stopped there.
    case pinMismatch(String)
}

/// Checks the server's addresses in order with `GET /v1/health`, without the token, over TLS
/// that trusts only the enrolled pin, and a short timeout each. Any answer through that
/// connection is the server (also an error status: it came with the enrolled key). Another key
/// stops the search: no other address is tried after it.
public enum ServerChooser {
    /// Seconds each address may take to answer.
    public static let timeout: TimeInterval = 2

    public static func choose(_ order: [String], pin: String, connector: Connector) async -> ServerChoice {
        for address in order {
            guard !Task.isCancelled else { return .noneAnswered }
            guard let url = URL(string: address) else { continue }
            let api = connector.api(base: url, pin: pin) { nil }
            do {
                _ = try await api.health(timeout: timeout)
                return .answered(address)
            } catch {
                if error.isPinMismatch { return .pinMismatch(address) }
                if error is CancellationError { return .noneAnswered }
                if error.isNetworkFailure { continue }
                return .answered(address)
            }
        }
        return .noneAnswered
    }
}
