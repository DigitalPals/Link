import Foundation

/// Another address of the same Link server: its home network address or its Tailscale
/// address. The server lists them (`server_addresses`, contract 3.1) and the phone picks one
/// by itself (`known`, `order`, `ServerChooser`); a person can also switch in Settings without
/// enrolling again. The server's key (the enrolled pin) must match at every address.
public enum ServerAddress {
    public enum Kind: Sendable, Equatable {
        case home, tailscale

        /// What Settings shows under "Server address".
        public var label: String {
            switch self {
            case .home: "Home network"
            case .tailscale: "Tailscale"
            }
        }

        /// The kind's name in the contract's vectors (`server_addresses.json`) and the log.
        public var wire: String {
            switch self {
            case .home: "home"
            case .tailscale: "tailscale"
            }
        }
    }

    /// At most this many addresses of the server are kept (`contract.MaxServerAddresses`).
    public static let maxKept = 8

    /// The server's `server_addresses` as the phone keeps them: each in the app's form
    /// (`https://host:port/`), once, in the server's order, at most `maxKept`; an entry that
    /// isn't a home network or Tailscale address is ignored. Nil when nothing usable is left
    /// (an empty or missing list): the list kept before stays.
    public static func learned(_ list: [String]) -> [String]? {
        var out: [String] = []
        for raw in list {
            guard let a = EnrollLink.normalizeApi(raw), !out.contains(a) else { continue }
            out.append(a)
            if out.count == maxKept { break }
        }
        return out.isEmpty ? nil : out
    }

    /// The addresses the phone knows: the one in use, the server's list, the one before the
    /// last switch, each once in that order.
    public static func known(inUse: String, server: [String], previous: String?) -> [String] {
        var out: [String] = []
        for a in [inUse] + server + (previous.map { [$0] } ?? []) where !out.contains(a) { out.append(a) }
        return out
    }

    /// The order to try `known` in (as `known` gives it: the one in use, the server's order,
    /// the rest): on the home network its home network addresses first, then Tailscale;
    /// elsewhere Tailscale first. Within a kind the order stays.
    public static func order(_ known: [String], onHomeNetwork: Bool) -> [String] {
        let first: Kind = onHomeNetwork ? .home : .tailscale
        return known.filter { kind(of: $0) == first } + known.filter { kind(of: $0) != first }
    }

    /// Literal private IPv4 addresses only. Never infer trust from this classification.
    public static func isLANAddress(_ ipv4: String) -> Bool {
        guard let o = EnrollLink.ipv4(ipv4) else { return false }
        return o[0] == 10 || (o[0] == 172 && (16...31).contains(o[1])) || (o[0] == 192 && o[1] == 168)
    }

    /// Prefer LAN addresses when a known server is on a Wi-Fi or wired subnet.
    public static func onHomeNetwork(_ interfaces: [LocalInterface], known: [String]) -> Bool {
        known.contains { base in
            let host = EnrollLink.host(of: base)
            return interfaces.contains { $0.contains(host) }
        }
    }

    /// Tailscale for a `*.ts.net` name or an address in 100.64.0.0/10; the home network
    /// otherwise.
    public static func kind(ofHost host: String) -> Kind {
        let h = host.lowercased()
        if h.hasSuffix(".ts.net") { return .tailscale }
        if let o = EnrollLink.ipv4(h), o[0] == 100, (64...127).contains(o[1]) { return .tailscale }
        return .home
    }

    /// The kind of an API base URL's host.
    public static func kind(of apiBase: String) -> Kind { kind(ofHost: EnrollLink.host(of: apiBase)) }

    /// What a person typed as `https://host:port/`, with the current address's port when
    /// the input names none (the call service listens on one port on every address); nil
    /// unless it is a home network or Tailscale address.
    public static func normalize(_ input: String, current apiBase: String) -> String? {
        let port = URLComponents(string: apiBase)?.port ?? EnrollLink.defaultPort
        return EnrollLink.normalizeApi(input, defaultPort: port)
    }

    /// "10.42.0.66", or "10.42.0.66:9443" when the port isn't 8443.
    public static func display(_ apiBase: String) -> String {
        let comps = URLComponents(string: apiBase)
        let host = comps?.host ?? ""
        if let port = comps?.port, port != EnrollLink.defaultPort { return "\(host):\(port)" }
        return host
    }

    /// The text that `normalize` turns back into `apiBase` from `current`: the display,
    /// with the port written out when the two addresses' ports differ.
    public static func input(for apiBase: String, current: String) -> String {
        let shown = display(apiBase)
        if normalize(shown, current: current) == apiBase { return shown }
        let comps = URLComponents(string: apiBase)
        return "\(comps?.host ?? ""):\(comps?.port ?? EnrollLink.defaultPort)"
    }
}

/// A live IPv4 address with the interface's own netmask.
public struct LocalAddress: Sendable, Equatable {
    public var ip: String
    public var prefix: Int

    public init(ip: String, prefix: Int) {
        self.ip = ip
        self.prefix = prefix
    }

    private func bits(_ host: String) -> UInt32? {
        guard ServerAddress.isLANAddress(host), let parts = EnrollLink.ipv4(host) else { return nil }
        return parts.reduce(UInt32(0)) { ($0 << 8) | UInt32($1) }
    }

    public func contains(_ host: String) -> Bool {
        guard let local = bits(ip), let remote = bits(host) else { return false }
        // The entire connected subnet must fit inside the private block.
        let minimum = switch local >> 24 {
        case 10: 8
        case 172: 12
        default: 16
        }
        guard (minimum...30).contains(prefix) else { return false }
        let mask = UInt32.max << (32 - prefix)
        let network = local & mask
        return (remote & mask) == network && remote != network && remote != (network | ~mask)
    }
}

public struct LocalInterface: Sendable, Equatable {
    public enum Kind: Sendable, Equatable { case wifi, wired, cellular, other }

    public var kind: Kind
    public var ipv4: [LocalAddress]

    public init(kind: Kind, ipv4: [LocalAddress]) {
        self.kind = kind
        self.ipv4 = ipv4
    }

    public func contains(_ host: String) -> Bool {
        (kind == .wifi || kind == .wired) && ipv4.contains { $0.contains(host) }
    }
}

/// The texts of Settings › Server address.
public enum AddressText {
    /// Link chooses between the server's addresses itself (contract 3.1).
    public static let automatic = "Link picks the home network or Tailscale address by itself."
    public static let intro = "Use another address of the same Link server, such as its Tailscale address for when you're away from home. Nothing changes until Link has checked that it's the same server."
    public static let notPrivate = "Use the Link server's home network or Tailscale address."
    public static let same = "Link already uses this address."
    public static let callLive = "Finish the call first. Nothing was changed."
    public static let pinMismatch = "That's not your Link server: its key is different. Nothing was changed."
    public static let unreachable = "Can't reach the Link server at that address. Nothing was changed."
    public static let unknownDevice = "The server at that address doesn't know this phone. Nothing was changed."
    public static let sipFailed = "Calls can't connect at that address. Nothing was changed."
    public static let saveFailed = "Couldn't save the new address. Nothing was changed."

    public static func refused(_ code: String) -> String {
        "The Link server at that address refused the request (\(code)). Nothing was changed."
    }

    public static func confirm(pinPrefix: String, display: String, kindLabel: String) -> String {
        "It's your Link server: its key matches (\(pinPrefix)). Switch to \(display) (\(kindLabel))? Calls, texts and updates then use this address."
    }
}
