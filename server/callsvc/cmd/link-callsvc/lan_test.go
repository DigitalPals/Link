package main

import (
	"net"
	"net/netip"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"

	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

func TestPortableLAN(t *testing.T) {
	t.Setenv("LINK_HOME_LAN", "192.168.8.0/22")
	n, err := readNetwork()
	if err != nil {
		t.Fatal(err)
	}
	base := n.detectAPIBaseURL("192.168.11.20:8443")
	if base != "https://192.168.11.20:8443" {
		t.Fatal(base)
	}
	bind := &net.TCPAddr{IP: net.IPv4zero, Port: 8443}
	if ip, ok := n.discoveryAddress(base, bind); !ok || ip.String() != "192.168.11.20" {
		t.Fatalf("discovery: %v %v", ip, ok)
	}
	for _, bad := range []string{"https://192.168.8.0:8443", "https://192.168.11.255:8443", "https://10.42.0.66:8443", "https://100.64.0.1:8443"} {
		if _, ok := n.discoveryAddress(bad, bind); ok || n.setServers(bad, nil) == nil {
			t.Errorf("accepted %s", bad)
		}
	}
	if err := n.setServers(base, []string{base}); err != nil || n.gatewayServer() != "192.168.11.20:9443" {
		t.Fatalf("default bind %q: %v", n.gatewayServer(), err)
	}
	t.Setenv("LINK_GATEWAY_BIND_IP", "192.168.9.4")
	if err := n.setServers(base, []string{base, "https://100.64.3.8:8443"}); err != nil || n.gatewayServer() != "192.168.9.4:9443" {
		t.Fatalf("override %q: %v", n.gatewayServer(), err)
	}
	for _, raw := range []string{"192.168.8.0", "192.168.11.255", "192.168.9.4", "192.168.11.20", "10.42.0.26", "100.64.0.2"} {
		if _, err := n.pixelAddress(raw); err == nil {
			t.Errorf("accepted Pixel %s", raw)
		}
	}
	pixel, err := n.pixelAddress("192.168.10.255")
	if err != nil {
		t.Fatal(err)
	}
	routers := []string{"192.168.8.1"}
	gw, phones, err := n.exclusions(pixel, routers, []string{"192.168.11.254"})
	if err != nil || !slices.Equal(gw, phones) || len(gw) != 5 {
		t.Fatalf("gateway %v, phones %v, %v", gw, phones, err)
	}
	for _, raw := range []string{"192.168.8.1", "192.168.11.254", "192.168.10.255", "192.168.9.4", "192.168.11.20"} {
		if !slices.Contains(phones, netip.MustParseAddr(raw)) {
			t.Errorf("missing %s", raw)
		}
	}
	if _, phones, err := n.exclusions(pixel, routers, nil); phones != nil || err != nil {
		t.Fatalf("missing phones list: %v %v", phones, err)
	}
	for _, raw := range []string{"10.42.0.1", "192.168.8.0", "192.168.11.255", "192.168.10.255", "100.64.0.1"} {
		if _, _, err := n.exclusions(pixel, routers, []string{raw}); err == nil {
			t.Errorf("accepted phone router %s", raw)
		}
		if _, _, err := n.exclusions(pixel, []string{raw}, routers); err == nil {
			t.Errorf("accepted gateway router %s", raw)
		}
	}
}

func TestConfiguredLANStartup(t *testing.T) {
	dir := t.TempDir()
	args := []string{"--state-dir=" + dir, "--ari-secret-file=" + filepath.Join(dir, "absent"), "--pixel-ip=172.20.8.27"}
	for _, tc := range []struct{ lan, base, gw, other string }{
		{"", "172.20.8.3", "172.20.8.3", ""},
		{"172.20.8.1/24", "172.20.8.3", "172.20.8.3", ""},
		{"172.20.8.0/24", "172.20.8.3", "10.42.0.66", ""},
		{"172.20.8.0/24", "172.20.8.3", "172.20.8.27", ""},
		{"172.20.8.0/24", "10.42.0.66", "172.20.8.3", ""},
		{"172.20.8.0/24", "172.20.8.3", "172.20.8.3", "https://192.168.0.1:8443"},
		{"172.20.8.0/24", "172.20.8.3", "172.20.8.3", "https://100.64.1.2:8443"},
	} {
		t.Setenv("LINK_HOME_LAN", tc.lan)
		t.Setenv("LINK_API_BASE_URL", "https://"+tc.base+":8443")
		t.Setenv("LINK_GATEWAY_BIND_IP", tc.gw)
		t.Setenv(apiAddressesEnv, tc.other)
		t.Setenv(phonesNotHomeEnv, "172.20.8.1")
		t.Setenv("LINK_TAILSCALE_ROUTERS", "172.20.8.1")
		err := runServe(args)
		if strings.HasPrefix(tc.other, "https://100.") {
			if err == nil || !strings.Contains(err.Error(), "read ARI credentials") {
				t.Fatalf("didn't reach ARI: %v", err)
			}
			_, st, err := store.Open(dir)
			if err != nil || !st.Pairing.SetupUntil.IsZero() {
				t.Fatalf("console installation allowed PIN claim: %v", err)
			}
			continue
		}
		if _, stat := os.Stat(filepath.Join(dir, "state.json")); !os.IsNotExist(stat) || err == nil {
			t.Fatalf("accepted or touched state for %+v: %v", tc, err)
		}
	}
}
