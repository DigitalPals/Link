package main

import (
	"errors"
	"net/netip"
	"path/filepath"
	"slices"
	"strings"
	"testing"
)

// TestPhonesNotHome: the list for phone management is the fixed addresses
// (home router, the line's box, Link), the Pixel's when set, and each
// subnet router; empty is not configured (nil); a bad setting is an error.
func TestPhonesNotHome(t *testing.T) {
	fixed := []netip.Addr{netip.MustParseAddr("10.42.0.1"), netip.MustParseAddr("10.42.0.25"), netip.MustParseAddr("10.42.0.66")}
	if got, err := defaultNetwork().phonesNotHome(netip.Addr{}, nil); got != nil || err != nil {
		t.Fatalf("unset: %v %v", got, err)
	}
	if got, err := defaultNetwork().phonesNotHome(netip.Addr{}, []string{"none"}); err != nil || !slices.Equal(got, fixed) {
		t.Fatalf("none: %v %v", got, err)
	}
	pixel := netip.MustParseAddr("10.42.0.26")
	got, err := defaultNetwork().phonesNotHome(pixel, []string{"10.42.1.23", "10.42.0.40", "10.42.1.23", "10.42.0.1"})
	want := append(slices.Clone(fixed), pixel, netip.MustParseAddr("10.42.1.23"), netip.MustParseAddr("10.42.0.40"))
	if err != nil || !slices.Equal(got, want) {
		t.Fatalf("routers: %v %v", got, err)
	}
	for _, bad := range [][]string{
		{"none", "10.42.0.40"}, {"10.42.0.40", "none"}, {"100.64.0.30"}, {"10.42.2.30"}, {"10.42.0.040"}, {"::1"},
		{"router"}, {""},
	} {
		if _, err := defaultNetwork().phonesNotHome(netip.Addr{}, bad); !errors.Is(err, errPhonesNotHome) {
			t.Fatalf("%q: %v", bad, err)
		}
	}
}

// A bad setting stops startup, from the environment or the flag; a good one
// or none gets past it (and stops later, at the missing ARI credentials). It
// works without a Pixel address, apart from the Gateway's settings.
func TestPhonesNotHomeStartup(t *testing.T) {
	t.Setenv("LINK_TAILSCALE_ROUTERS", "")
	dir := t.TempDir()
	base := []string{"--state-dir=" + dir, "--ari-secret-file=" + filepath.Join(dir, "missing-ari.json")}
	for _, c := range []struct {
		env  string
		args []string
		bad  bool
	}{
		{"10.42.1.23,10.42.0.40", nil, false},
		{"", nil, false},
		{"none", nil, false},
		{"", []string{"--phones-not-home=10.42.1.23", "--phones-not-home=10.42.0.40"}, false},
		{"100.64.0.1", []string{"--phones-not-home=none"}, false},
		{"100.64.0.1", nil, true},
		{"", []string{"--phones-not-home=10.42.9.9"}, true},
		{"", []string{"--phones-not-home="}, true},
		{"10.42.1.23", []string{"--phones-not-home=none", "--phones-not-home=10.42.0.40"}, true},
	} {
		t.Setenv(phonesNotHomeEnv, c.env)
		// The flag package reports a flag's own error as text.
		err := runServe(append(append([]string{}, c.args...), base...))
		if err == nil || strings.Contains(err.Error(), errPhonesNotHome.Error()) != c.bad {
			t.Fatalf("%+v: %v", c, err)
		}
	}
}
