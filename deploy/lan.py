"""One address policy for the Proxmox installer and the guest scripts."""

from ipaddress import IPv4Address, IPv4Network
import sys

DIALING_PROFILES = ("nl-generic", "nl-odido", "be-generic")


def exclusions(lan, server, router, gateway, routers):
    network = IPv4Network(lan)
    private = ("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16")
    if (str(network) != lan or network.prefixlen > 29 or
            not any(network.subnet_of(IPv4Network(block)) for block in private)):
        raise ValueError("--lan must be a canonical private IPv4 network (RFC 1918, /8 to /29)")

    def host(value):
        address = IPv4Address(value)
        if (str(address) != value or address not in network or
                address in (network.network_address, network.broadcast_address)):
            raise ValueError(f"{value!r} must be a usable host on {lan}")
        return address

    if len({host(server), host(router), host(gateway)}) != 3:
        raise ValueError("the server, router and Gateway phone need separate addresses")
    # Include the default router even without a VPN. It too may rewrite the
    # source address of traffic originating outside the home.
    excluded = {host(router)}
    if routers != "none":
        excluded.update(host(value) for value in routers.split(","))
    if host(gateway) in excluded or host(server) in excluded:
        raise ValueError("a subnet router cannot also be the server or Gateway phone")
    return ",".join(map(str, sorted(excluded)))


if __name__ == "__main__":
    try:
        print(exclusions(*sys.argv[1:]))
    except (ValueError, TypeError) as e:
        sys.exit(f"Invalid Link LAN settings: {e}")
