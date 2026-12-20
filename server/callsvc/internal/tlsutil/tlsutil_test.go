package tlsutil

import (
	"os"
	"path/filepath"
	"testing"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

func TestLoadOrCreatePersistsStableSPKIPin(t *testing.T) {
	dir := t.TempDir()
	m1, err := LoadOrCreate(dir, []string{"10.42.0.40", "link.ts.net"})
	if err != nil {
		t.Fatalf("LoadOrCreate first: %v", err)
	}
	if len(m1.SPKIPin) != 43 {
		t.Fatalf("SPKIPin length = %d, want 43", len(m1.SPKIPin))
	}
	// Pin must be accepted by contract.BuildEnrollURI.
	if _, err := contract.BuildEnrollURI(contract.EnrollInfo{
		APIBaseURL: "https://10.42.0.40:8443",
		Code:       contract.NewEnrollmentCode(),
		SPKIPin:    m1.SPKIPin,
	}); err != nil {
		t.Fatalf("BuildEnrollURI rejected generated pin: %v", err)
	}

	fi, err := os.Stat(filepath.Join(dir, "tls.key"))
	if err != nil {
		t.Fatal(err)
	}
	if fi.Mode().Perm() != 0o600 {
		t.Fatalf("tls.key mode = %o, want 0600", fi.Mode().Perm())
	}

	m2, err := LoadOrCreate(dir, []string{"10.42.0.40"})
	if err != nil {
		t.Fatalf("LoadOrCreate reload: %v", err)
	}
	if m2.SPKIPin != m1.SPKIPin {
		t.Fatalf("SPKIPin changed across reload: %q vs %q", m1.SPKIPin, m2.SPKIPin)
	}

	// Missing tls.crt with existing tls.key must re-issue the cert with the same key & SPKI pin.
	if err := os.Remove(filepath.Join(dir, "tls.crt")); err != nil {
		t.Fatal(err)
	}
	m3, err := LoadOrCreate(dir, []string{"10.42.0.40"})
	if err != nil {
		t.Fatalf("LoadOrCreate with missing cert: %v", err)
	}
	if m3.SPKIPin != m1.SPKIPin {
		t.Fatalf("SPKIPin changed when regenerating cert from existing key: %q vs %q", m1.SPKIPin, m3.SPKIPin)
	}

	// Missing tls.key with existing tls.crt must refuse to silently rotate the pin.
	if err := os.Remove(filepath.Join(dir, "tls.key")); err != nil {
		t.Fatal(err)
	}
	if _, err := LoadOrCreate(dir, []string{"10.42.0.40"}); err == nil {
		t.Fatal("expected error when tls.key is missing while tls.crt exists")
	}
}

// A certificate made before the server had a Tailscale address gets that
// address added at the next start, with the same key, so every enrolled
// phone's pin still matches; the old certificate is kept beside it.
func TestLoadOrCreateAddsMissingHostsWithTheSameKey(t *testing.T) {
	dir := t.TempDir()
	m1, err := LoadOrCreate(dir, []string{"10.42.0.66"})
	if err != nil {
		t.Fatal(err)
	}
	if m1.Reissued {
		t.Fatal("a new certificate reported as re-issued")
	}
	before, _ := os.ReadFile(filepath.Join(dir, "tls.crt"))
	key, _ := os.ReadFile(filepath.Join(dir, "tls.key"))

	hosts := []string{"10.42.0.66", "100.101.102.103", "demo-pbx.tail1234.ts.net"}
	m2, err := LoadOrCreate(dir, hosts)
	if err != nil {
		t.Fatal(err)
	}
	if !m2.Reissued {
		t.Fatal("missing hosts didn't re-issue the certificate")
	}
	if m2.SPKIPin != m1.SPKIPin {
		t.Fatalf("pin changed: %s -> %s", m1.SPKIPin, m2.SPKIPin)
	}
	if after, _ := os.ReadFile(filepath.Join(dir, "tls.key")); string(after) != string(key) {
		t.Fatal("tls.key was rewritten")
	}
	if prev, err := os.ReadFile(filepath.Join(dir, "tls.crt.previous")); err != nil || string(prev) != string(before) {
		t.Fatalf("old certificate not kept as tls.crt.previous: %v", err)
	}
	for _, h := range append(hosts, "link-asterisk", "localhost", "127.0.0.1", "::1") {
		if err := m2.Leaf.VerifyHostname(h); err != nil {
			t.Errorf("re-issued certificate doesn't name %s: %v", h, err)
		}
	}
	if fi, err := os.Stat(filepath.Join(dir, "tls.crt")); err != nil || fi.Mode().Perm() != 0o600 {
		t.Fatalf("tls.crt mode: %v %v", fi, err)
	}

	// Named already: loaded as it is, nothing re-issued.
	cur, _ := os.ReadFile(filepath.Join(dir, "tls.crt"))
	m3, err := LoadOrCreate(dir, hosts[:2])
	if err != nil || m3.Reissued || m3.SPKIPin != m1.SPKIPin {
		t.Fatalf("reload: %+v %v", m3, err)
	}
	if again, _ := os.ReadFile(filepath.Join(dir, "tls.crt")); string(again) != string(cur) {
		t.Fatal("certificate rewritten although it names every host")
	}
	// A host no longer configured stays named: dropping it changes nothing.
	if err := m3.Leaf.VerifyHostname("demo-pbx.tail1234.ts.net"); err != nil {
		t.Fatal(err)
	}
}

// A certificate whose key Link can't re-sign with (not ECDSA, as Link makes
// them) is served as it is: the pin is what phones check, never a new key.
func TestLoadOrCreateKeepsForeignCertificateWhenHostsMissing(t *testing.T) {
	dir := t.TempDir()
	writeRSAPair(t, dir, "10.42.0.66")
	m, err := LoadOrCreate(dir, []string{"10.42.0.66", "100.101.102.103"})
	if err != nil {
		t.Fatal(err)
	}
	if m.Reissued || len(m.Unnamed) != 1 || m.Unnamed[0] != "100.101.102.103" {
		t.Fatalf("got reissued=%v unnamed=%v", m.Reissued, m.Unnamed)
	}
	if _, err := os.Stat(filepath.Join(dir, "tls.crt.previous")); !os.IsNotExist(err) {
		t.Fatalf("tls.crt.previous written: %v", err)
	}
}
