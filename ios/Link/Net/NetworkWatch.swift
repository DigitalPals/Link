import Darwin
import Foundation
import LinkKit
import Network

/// The phone's network, for choosing the server's address (contract 3.1): every change of
/// path (Wi-Fi, mobile data, a VPN such as Tailscale coming or going) is passed on, and the
/// model waits for the network to settle; and whether the phone is on the home network, read
/// when the model chooses.
@MainActor
final class NetworkWatch {
    var onChange: (@MainActor () -> Void)?
    private let monitor = NWPathMonitor()
    /// The kinds iOS gives the path's interfaces, by name.
    private var kinds: [String: LocalInterface.Kind] = [:]
    private var started = false

    deinit { monitor.cancel() }

    func start() {
        monitor.pathUpdateHandler = { [weak self] path in
            let kinds = Dictionary(path.availableInterfaces.map { ($0.name, Self.kind($0.type)) }, uniquingKeysWith: { a, _ in a })
            MainActor.assumeIsolated { self?.changed(kinds) }
        }
        monitor.start(queue: .main)
    }

    /// The first answer is the network at launch, which the launch's own choice covers.
    private func changed(_ kinds: [String: LocalInterface.Kind]) {
        self.kinds = kinds
        guard started else {
            started = true
            return
        }
        onChange?()
    }

    /// For address ordering only. Enrollment still pins the full server key.
    func onHomeNetwork(_ known: [String]) -> Bool {
        ServerAddress.onHomeNetwork(Self.interfaces(ipv4: Self.ipv4ByInterface(), kinds: kinds), known: known)
    }

    static func interfaces(ipv4: [String: [LocalAddress]], kinds: [String: LocalInterface.Kind]) -> [LocalInterface] {
        ipv4.keys.sorted().map { LocalInterface(kind: kind(named: $0, path: kinds), ipv4: ipv4[$0] ?? []) }
    }

    /// The kind iOS gives the interface, else by its name: `en…` Wi-Fi or a wired adapter,
    /// `pdp_ip…` mobile data, anything else (`utun…` VPN tunnels, `lo0`, `awdl0`) other.
    static func kind(named name: String, path: [String: LocalInterface.Kind]) -> LocalInterface.Kind {
        if let k = path[name] { return k }
        if name.hasPrefix("en") { return .wifi }
        if name.hasPrefix("pdp_ip") { return .cellular }
        return .other
    }

    nonisolated static func kind(_ type: NWInterface.InterfaceType) -> LocalInterface.Kind {
        switch type {
        case .wifi: .wifi
        case .wiredEthernet: .wired
        case .cellular: .cellular
        default: .other
        }
    }

    /// The IPv4 addresses of the interfaces that are up, by interface name (`getifaddrs`).
    nonisolated static func ipv4ByInterface() -> [String: [LocalAddress]] {
        var out: [String: [LocalAddress]] = [:]
        var head: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&head) == 0 else { return out }
        defer { freeifaddrs(head) }
        var next = head
        while let ifa = next {
            next = ifa.pointee.ifa_next
            guard let sa = ifa.pointee.ifa_addr, sa.pointee.sa_family == sa_family_t(AF_INET),
                  let mask = ifa.pointee.ifa_netmask, ifa.pointee.ifa_flags & UInt32(IFF_UP) != 0
            else { continue }
            var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
            guard getnameinfo(sa, socklen_t(sa.pointee.sa_len), &host, socklen_t(host.count), nil, 0, NI_NUMERICHOST) == 0 else { continue }
            let address = host.withUnsafeBufferPointer { String(cString: $0.baseAddress!) }
            let prefix = mask.withMemoryRebound(to: sockaddr_in.self, capacity: 1) {
                $0.pointee.sin_addr.s_addr.nonzeroBitCount
            }
            out[String(cString: ifa.pointee.ifa_name), default: []].append(LocalAddress(ip: address, prefix: prefix))
        }
        return out
    }
}
