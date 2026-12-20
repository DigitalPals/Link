/// One observation on the phone. The call ID goes in the path. Device identity
/// comes from authentication. No caller details or system error text.
public struct RingReport: Codable, Sendable, Equatable {
    enum CodingKeys: String, CodingKey {
        case ring, source, event
        case receivedAtMs = "received_at_ms"
        case elapsedMs = "elapsed_ms"
    }

    public let ring: Int
    public let source: String
    public let event: String
    public let receivedAtMs: Int64
    public let elapsedMs: Int64
}
