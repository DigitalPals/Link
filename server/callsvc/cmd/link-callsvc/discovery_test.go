package main

import (
	"encoding/json"
	"fmt"
	"net"
	"net/netip"
	"os"
	"testing"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

func TestDiscoveryAddress(t *testing.T) {
	lan := "https://10.42.0.66:8443"
	for _, test := range []struct {
		base, bind string
		port       int
		want       bool
	}{
		{lan, "0.0.0.0", 8443, true},
		{lan, "10.42.0.66", 8443, true},
		{"https://10.42.1.22:8443", "::", 8443, true},
		{lan, "127.0.0.1", 8443, false},
		{lan, "::", 9443, false},
		{"https://10.42.0.66:9443", "::", 8443, false},
		{"https://100.64.1.2:8443", "::", 8443, false},
		{"https://link.example.ts.net:8443", "::", 8443, false},
		{"https://10.42.2.1:8443", "::", 8443, false},
		{"https://127.0.0.1:8443", "::", 8443, false},
	} {
		_, ok := defaultNetwork().discoveryAddress(test.base, &net.TCPAddr{IP: net.ParseIP(test.bind), Port: test.port})
		if ok != test.want {
			t.Errorf("%+v: advertised=%t", test, ok)
		}
	}
}

func TestSharedLANDiscovery(t *testing.T) {
	var cases []struct {
		Local, Host  string
		Prefix, Port int
		Accepted     bool
	}
	raw, err := os.ReadFile("../../contract/testdata/lan_discovery.json")
	if err != nil || json.Unmarshal(raw, &cases) != nil || len(cases) == 0 {
		t.Fatalf("read LAN discovery vectors: %v", err)
	}
	for _, c := range cases {
		prefix := netip.PrefixFrom(netip.MustParseAddr(c.Local), c.Prefix).Masked()
		lan, err := contract.ParseHomeLAN(prefix.String())
		if err != nil {
			if c.Accepted {
				t.Errorf("invalid subnet %+v: %v", c, err)
			}
			continue
		}
		home := homeNetwork{prefix: lan}
		base := fmt.Sprintf("https://%s:%d", c.Host, c.Port)
		_, ok := home.discoveryAddress(base, &net.TCPAddr{IP: net.IPv4zero, Port: 8443})
		if ok != c.Accepted {
			t.Errorf("%+v: got %t", c, ok)
		}
	}
}
