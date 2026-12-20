import Darwin
import Foundation
import LinkKit

/// Resolve DNS-SD records without opening a socket to the advertised destination.
/// The TLS probe only sees literal home addresses on the Link API port.
struct BonjourDiscovery: ServerDiscovery {
    func browse(seconds: TimeInterval) async -> [DiscoveredService] {
        await BrowseSession().collect(seconds: seconds)
    }
}

/// NetService delivers callbacks on the run loop where browsing starts. It exposes
/// the address records before connecting, so the app can reject other networks.
@MainActor
private final class BrowseSession: NSObject, @preconcurrency NetServiceBrowserDelegate, @preconcurrency NetServiceDelegate {
    private let browser = NetServiceBrowser()
    private var services: [NetService] = []
    private var results: [DiscoveredService] = []

    func collect(seconds: TimeInterval) async -> [DiscoveredService] {
        browser.delegate = self
        browser.searchForServices(ofType: HomeServer.serviceType + ".", inDomain: "local.")
        defer {
            browser.delegate = nil
            browser.stop()
            for service in services {
                service.delegate = nil
                service.stop()
            }
        }
        let deadline = ContinuousClock.now.advanced(by: .seconds(seconds))
        while !Task.isCancelled && ContinuousClock.now < deadline {
            try? await Task.sleep(for: .milliseconds(100))
            if results.count >= 4 { break }
        }
        return results
    }

    func netServiceBrowser(_ browser: NetServiceBrowser, didFind service: NetService, moreComing: Bool) {
        guard services.count < 8, !services.contains(service) else { return }
        services.append(service)
        service.delegate = self
        service.resolve(withTimeout: 3)
    }

    func netServiceDidResolveAddress(_ sender: NetService) {
        guard sender.port == HomeServer.port else { return }
        let interfaces = NetworkWatch.interfaces(ipv4: NetworkWatch.ipv4ByInterface(), kinds: [:])
        for data in sender.addresses ?? [] where data.count >= MemoryLayout<sockaddr_in>.size {
            var addr = data.withUnsafeBytes { $0.loadUnaligned(as: sockaddr_in.self) }
            guard addr.sin_family == AF_INET else { continue }
            let host = withUnsafeBytes(of: &addr.sin_addr) { $0.map(String.init).joined(separator: ".") }
            guard interfaces.contains(where: { $0.contains(host) }), HomeServer.candidate(host: host, port: sender.port) != nil else { continue }
            let endpoint = DiscoveredService(host: host, port: sender.port)
            if !results.contains(endpoint) { results.append(endpoint) }
        }
    }
}
