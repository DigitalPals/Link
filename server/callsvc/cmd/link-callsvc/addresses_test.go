package main

import (
	"context"
	"crypto/x509"
	"encoding/pem"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestAPIAddressSetting(t *testing.T) {
	addrs, hosts, err := apiAddresses("https://10.42.0.66:8443", []string{"https://100.101.102.103:8443", "https://demo-pbx.tail1234.ts.net:8443"})
	if err != nil {
		t.Fatal(err)
	}
	if got := strings.Join(addrs, " "); got != "https://10.42.0.66:8443 https://100.101.102.103:8443 https://demo-pbx.tail1234.ts.net:8443" {
		t.Fatalf("addresses %q", got)
	}
	if got := strings.Join(hosts, " "); got != "10.42.0.66 100.101.102.103 demo-pbx.tail1234.ts.net" {
		t.Fatalf("tls hosts %q", got)
	}
	// The main address keeps naming the certificate even when phones can't use it.
	addrs, hosts, err = apiAddresses("https://127.0.0.1:8443", nil)
	if err != nil || len(addrs) != 0 || strings.Join(hosts, " ") != "127.0.0.1" {
		t.Fatalf("loopback main: %v %v %v", addrs, hosts, err)
	}
	for _, bad := range []string{"https://8.8.8.8:8443", "http://100.101.102.103:8443", "100.101.102.103", "https://100.101.102.103:8443/v1"} {
		if _, _, err := apiAddresses("https://10.42.0.66:8443", []string{bad}); !errors.Is(err, errAPIAddresses) {
			t.Errorf("%q: got %v, want errAPIAddresses", bad, err)
		}
	}
}

func TestAPIAddressesAtStartup(t *testing.T) {
	dir := t.TempDir()
	base := []string{"--state-dir=" + dir, "--ari-secret-file=" + filepath.Join(dir, "missing-ari.json"), "--api-base-url=https://10.42.0.66:8443"}

	// A bad address stops the service before it touches its state.
	t.Setenv(apiAddressesEnv, "https://8.8.8.8:8443")
	if err := runServeContext(context.Background(), base); !errors.Is(err, errAPIAddresses) {
		t.Fatalf("bad env: got %v, want errAPIAddresses", err)
	}
	if _, err := os.Stat(filepath.Join(dir, "tls.key")); !os.IsNotExist(err) {
		t.Fatalf("state touched: %v", err)
	}

	// The flag wins over the environment; the certificate names every address.
	args := append([]string{"--api-address=https://100.101.102.103:8443", "--api-address=https://demo-pbx.tail1234.ts.net:8443"}, base...)
	err := runServeContext(context.Background(), args)
	if err == nil || !strings.Contains(err.Error(), "read ARI credentials") {
		t.Fatalf("got %v, want startup to reach ARI", err)
	}
	raw, err := os.ReadFile(filepath.Join(dir, "tls.crt"))
	if err != nil {
		t.Fatal(err)
	}
	block, _ := pem.Decode(raw)
	leaf, err := x509.ParseCertificate(block.Bytes)
	if err != nil {
		t.Fatal(err)
	}
	for _, h := range []string{"10.42.0.66", "100.101.102.103", "demo-pbx.tail1234.ts.net"} {
		if err := leaf.VerifyHostname(h); err != nil {
			t.Errorf("certificate doesn't name %s: %v", h, err)
		}
	}
}
