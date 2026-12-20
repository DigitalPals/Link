import LinkKit
import XCTest
@testable import Link

/// The phone's interfaces as Link reads them to tell whether it is on the home network
/// (contract 3.1, "Order"). Made-up addresses only.
@MainActor
final class NetworkWatchTests: XCTestCase {
    func testTheInterfacesIPv4AddressesAreRead() {
        XCTAssertEqual(NetworkWatch.ipv4ByInterface()["lo0"]?.contains { $0.ip == "127.0.0.1" && $0.prefix == 8 }, true)
    }

    func testWiFiOrWiredOnTheHomeLANIsHome() {
        let kinds: [String: NWKind] = ["en0": .wifi, "pdp_ip0": .cellular, "utun3": .other]
        XCTAssertTrue(home(["en0": ["10.42.0.23"], "utun3": ["100.101.1.2"]], kinds))
        XCTAssertTrue(home(["en5": ["10.42.1.7"]], [:]), "a wired adapter iOS didn't name: by its name")
        XCTAssertFalse(home(["en0": ["192.168.178.20"], "pdp_ip0": ["10.42.0.5"]], kinds), "mobile data in that range isn't home")
        XCTAssertFalse(home(["utun3": ["10.42.0.5"]], kinds), "a VPN's tunnel isn't home")
        XCTAssertFalse(home([:], kinds))
    }

    func testKindsByName() {
        XCTAssertEqual(NetworkWatch.kind(named: "en0", path: [:]), .wifi)
        XCTAssertEqual(NetworkWatch.kind(named: "pdp_ip1", path: [:]), .cellular)
        XCTAssertEqual(NetworkWatch.kind(named: "utun4", path: [:]), .other)
        XCTAssertEqual(NetworkWatch.kind(named: "en2", path: ["en2": .wired]), .wired)
    }

    private typealias NWKind = LocalInterface.Kind

    private func home(_ ipv4: [String: [String]], _ kinds: [String: NWKind]) -> Bool {
        let addresses = ipv4.mapValues { $0.map { LocalAddress(ip: $0, prefix: 23) } }
        return ServerAddress.onHomeNetwork(NetworkWatch.interfaces(ipv4: addresses, kinds: kinds), known: ["https://10.42.0.66:8443/"])
    }
}
