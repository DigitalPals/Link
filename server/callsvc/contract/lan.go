package contract

import (
	"errors"
	"net/netip"
)

// ParseHomeLAN accepts exactly one canonical IPv4 network entirely inside
// RFC 1918. The address and prefix length must both fit the enclosing range.
func ParseHomeLAN(raw string) (netip.Prefix, error) {
	p, err := netip.ParsePrefix(raw)
	if err == nil && p.String() == raw && p == p.Masked() && p.Addr().Is4() && p.Bits() >= 8 && p.Bits() <= 30 {
		for _, private := range rfc1918 {
			if private.Contains(p.Addr()) && p.Bits() >= private.Bits() {
				return p, nil
			}
		}
	}
	return netip.Prefix{}, errors.New("LINK_HOME_LAN must be a canonical private IPv4 network (/8 through /30 within RFC 1918)")
}

// LANHost excludes the network and directed broadcast addresses as well as
// addresses outside the configured home prefix.
func LANHost(home netip.Prefix, ip netip.Addr) bool {
	return home.Contains(ip) && ip != home.Addr() && home.Contains(ip.Next())
}

// ClientNetworks replaces the default LAN. Loopback and Tailscale can reach
// the ordinary API but are never home for pairing or administration.
func ClientNetworks(home netip.Prefix) []string {
	return []string{"127.0.0.1/32", "::1/128", home.String(), "100.64.0.0/10", "fd7a:115c:a1e0::/48"}
}
