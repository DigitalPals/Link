package contract

import (
	"net/netip"
	"slices"
	"testing"
)

func TestHomeLANBoundaries(t *testing.T) {
	for _, raw := range []string{"10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "172.31.255.252/30", HomeLAN} {
		p, err := ParseHomeLAN(raw)
		if err != nil || p.String() != raw || !slices.Contains(ClientNetworks(p), raw) {
			t.Errorf("%s: %v", raw, err)
		}
	}
	for _, raw := range []string{
		"", " 10.1.0.0/16", "10.1.0.0/16 ", "010.0.0.0/8", "10.0.0.0/08", "10.1.2.3/24", "10.0.0.0/7",
		"172.16.0.0/11", "172.32.0.0/16", "192.168.0.0/15", "192.168.1.0/31", "192.168.1.1/32",
		"100.64.0.0/10", "127.0.0.0/8", "169.254.0.0/16", "8.0.0.0/8", "0.0.0.0/0", "fd00::/8", "::ffff:10.0.0.0/104",
	} {
		if _, err := ParseHomeLAN(raw); err == nil {
			t.Errorf("accepted %q", raw)
		}
	}
	p := netip.MustParsePrefix("192.168.4.4/30")
	for host, want := range map[string]bool{"192.168.4.4": false, "192.168.4.5": true, "192.168.4.6": true, "192.168.4.7": false, "192.168.4.8": false} {
		if LANHost(p, netip.MustParseAddr(host)) != want {
			t.Errorf("%s: want %t", host, want)
		}
	}
}
