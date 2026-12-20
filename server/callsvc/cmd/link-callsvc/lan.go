package main

import (
	"errors"
	"net/netip"
	"os"
	"slices"
	"strings"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

// One immutable per-service network policy. Never add a new LAN alongside
// the old one. The fixed exclusions belong only to the original installation.
type homeNetwork struct {
	prefix     netip.Prefix
	configured bool
	gateway    netip.Addr
	reserved   []netip.Addr
}

func defaultNetwork() homeNetwork {
	ip := netip.MustParseAddr("10.42.0.66")
	return homeNetwork{
		prefix:   netip.MustParsePrefix(contract.HomeLAN),
		gateway:  ip,
		reserved: []netip.Addr{netip.MustParseAddr("10.42.0.1"), netip.MustParseAddr("10.42.0.25"), ip},
	}
}

func readNetwork() (homeNetwork, error) {
	raw, configured := os.LookupEnv("LINK_HOME_LAN")
	if !configured {
		return defaultNetwork(), nil
	}
	prefix, err := contract.ParseHomeLAN(raw)
	return homeNetwork{prefix: prefix, configured: true}, err
}

func (n *homeNetwork) reserve(ip netip.Addr) {
	if !slices.Contains(n.reserved, ip) {
		n.reserved = append(n.reserved, ip)
	}
}

// Use the normalized main API address for Gateway TLS unless explicitly bound elsewhere.
// Exclude every local API address from the pool of possible owner phones.
func (n *homeNetwork) setServers(base string, addresses []string) error {
	if n.configured {
		addr, err := netip.ParseAddrPort(strings.TrimPrefix(base, "https://"))
		if err != nil || !strings.HasPrefix(base, "https://") || !contract.LANHost(n.prefix, addr.Addr()) {
			return errors.New("LINK_API_BASE_URL must name a host in LINK_HOME_LAN")
		}
		n.gateway = addr.Addr()
	}
	if raw, set := os.LookupEnv("LINK_GATEWAY_BIND_IP"); set {
		ip, err := netip.ParseAddr(raw)
		if err != nil || !contract.LANHost(n.prefix, ip) {
			return errors.New("LINK_GATEWAY_BIND_IP must be a canonical IPv4 host on the home LAN")
		}
		n.gateway = ip
	}
	n.reserve(n.gateway)
	for _, address := range addresses {
		if contract.ServerAddressKind(address) == contract.ServerAddressTailscale {
			continue
		}
		addr, err := netip.ParseAddrPort(strings.TrimPrefix(address, "https://"))
		if err == nil && contract.LANHost(n.prefix, addr.Addr()) {
			n.reserve(addr.Addr())
		} else if n.configured {
			return errors.New("additional LAN API addresses must be in LINK_HOME_LAN")
		}
	}
	return nil
}

func (n homeNetwork) gatewayServer() string {
	return netip.AddrPortFrom(n.gateway, 9443).String()
}

// Keep both legacy switches. On configured networks a router listed for
// either service is excluded from both. Never fill in a missing phone list.
func (n homeNetwork) exclusions(pixel netip.Addr, routers, phoneRouters []string) (gateway, phones []netip.Addr, err error) {
	if pixel.IsValid() || n.configured && len(routers) > 0 {
		gateway, err = n.notHome(pixel, routers)
		if err != nil {
			return nil, nil, err
		}
	}
	phones, err = n.phonesNotHome(pixel, phoneRouters)
	if err != nil {
		return nil, nil, err
	}
	if n.configured && phones != nil && gateway != nil {
		for _, ip := range gateway {
			if !slices.Contains(phones, ip) {
				phones = append(phones, ip)
			}
		}
		gateway = phones
	}
	return gateway, phones, nil
}
