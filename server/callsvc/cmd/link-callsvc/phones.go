package main

import (
	"errors"
	"fmt"
	"net/netip"
	"slices"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

// The device API's own not-home list for phone management (section 4.13):
// making a code to add a phone, and using a code made in an app, need a
// phone on the home LAN. Tailscale and loopback never count as home, and
// neither does a home-LAN address that carries traffic from elsewhere: a
// Tailscale subnet router with SNAT gives a remote phone its own LAN
// address. The list is required with or without a Gateway. With an explicit
// home LAN, homeNetwork.exclusions adds routers from either list to both.
const (
	phonesNotHomeFlag = "phones-not-home"
	phonesNotHomeEnv  = "LINK_PHONES_NOT_HOME"
)

var errPhonesNotHome = errors.New("check --" + phonesNotHomeFlag + " (" + phonesNotHomeEnv + ")")

// phonesNotHome builds the list from the setting: the home-LAN address of
// each Tailscale subnet router (canonical IPv4 inside the home LAN), or
// "none" alone when no subnet router routes the home network. The reserved
// addresses and the Pixel's (when set) are always on it. An empty setting
// is not configured: nil, and the device API refuses every home-only
// request (it fails closed) while Link otherwise runs as before. A bad
// setting stops startup.
func (n homeNetwork) phonesNotHome(pixel netip.Addr, values []string) ([]netip.Addr, error) {
	if len(values) == 0 {
		return nil, nil
	}
	out := slices.Clone(n.reserved)
	if pixel.IsValid() {
		out = append(out, pixel)
	}
	if len(values) == 1 && values[0] == "none" {
		return out, nil
	}
	for _, value := range values {
		if value == "none" {
			return nil, fmt.Errorf("%w: none can't be combined with an address", errPhonesNotHome)
		}
		ip, err := netip.ParseAddr(value)
		if err != nil || !ip.Is4() || ip.String() != value {
			return nil, fmt.Errorf("%w: %q isn't a canonical IPv4 address or none", errPhonesNotHome, value)
		}
		if !contract.LANHost(n.prefix, ip) {
			return nil, fmt.Errorf("%w: %s is outside the home LAN", errPhonesNotHome, value)
		}
		if n.configured && ip == pixel {
			return nil, fmt.Errorf("%w: a router cannot be the Pixel", errPhonesNotHome)
		}
		if !slices.Contains(out, ip) {
			out = append(out, ip)
		}
	}
	return out, nil
}
