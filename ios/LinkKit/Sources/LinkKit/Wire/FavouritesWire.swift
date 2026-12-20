import Foundation

// Favourites (docs/call-service-api.md 4.8): one ordered list of numbers on the Link server,
// shared by every enabled phone. Numbers only, in E.164 after `NormalizeOutbound`; names,
// labels and contact ids never reach the server.

/// One favourite: a number, never a contact.
public struct Favourite: Codable, Sendable, Equatable, Hashable {
    public var number: String

    public init(number: String) {
        self.number = number
    }
}

/// `GET /v1/favourites` and the answer to a `PUT`: the whole list in order, and its version.
public struct FavouritesResponse: Codable, Sendable, Equatable {
    public var favourites: [Favourite]
    public var version: Int64

    public init(favourites: [Favourite], version: Int64) {
        self.favourites = favourites
        self.version = version
    }

    public init(numbers: [String], version: Int64) {
        self.init(favourites: numbers.map(Favourite.init), version: version)
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        favourites = try c.decodeIfPresent([Favourite].self, forKey: .favourites) ?? []
        version = try c.decode(Int64.self, forKey: .version)
    }

    public var numbers: [String] { favourites.map(\.number) }
}

/// `PUT /v1/favourites`: the whole new list, and the version it was made from. A list
/// changed meanwhile (by the other phone) is refused with `409 favourites_changed`.
public struct FavouritesPutRequest: Codable, Sendable, Equatable {
    public var favourites: [Favourite]
    public var version: Int64

    public init(favourites: [Favourite], version: Int64) {
        self.favourites = favourites
        self.version = version
    }

    public init(numbers: [String], version: Int64) {
        self.init(favourites: numbers.map(Favourite.init), version: version)
    }
}

/// The event stream's `favourites` event: the list changed; read it again.
public struct FavouritesEvent: Codable, Sendable, Equatable {
    public var version: Int64

    public init(version: Int64) {
        self.version = version
    }
}
