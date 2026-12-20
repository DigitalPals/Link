package sipconf

import (
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

func TestSyncWritesMobileEndpoints(t *testing.T) {
	dir := t.TempDir()
	outPath := filepath.Join(dir, "mobile_endpoints.conf")
	w := &Writer{Path: outPath}

	id := contract.NewDeviceID()
	user := contract.SIPUsername(id)
	pw := contract.NewSIPPassword()
	ha1 := ComputeMD5Cred(user, contract.SIPRealm, pw)

	if err := w.Sync([]Endpoint{{Username: user, MD5Cred: ha1}}); err != nil {
		t.Fatalf("Sync: %v", err)
	}
	fi, err := os.Stat(outPath)
	if err != nil {
		t.Fatal(err)
	}
	if fi.Mode().Perm() != 0o640 {
		t.Fatalf("mode = %o, want 0640", fi.Mode().Perm())
	}
	raw, err := os.ReadFile(outPath)
	if err != nil {
		t.Fatal(err)
	}
	text := string(raw)
	for _, want := range []string{
		"[" + user + "-auth]",
		"auth_type=md5",
		"realm=link",
		"username=" + user,
		"md5_cred=" + ha1,
		"[" + user + "](mobile-aor-template)",
		"[" + user + "](mobile-endpoint-template)",
		"aors=" + user,
		"auth=" + user + "-auth",
	} {
		if !strings.Contains(text, want) {
			t.Errorf("missing %q in:\n%s", want, text)
		}
	}
	if strings.Contains(text, pw) {
		t.Fatal("plaintext SIP password must not be written to mobile_endpoints.conf")
	}
}

func TestRenderRejectsInvalidInputs(t *testing.T) {
	if _, err := Render([]Endpoint{{Username: "bad;injection", MD5Cred: strings.Repeat("a", 32)}}); err == nil {
		t.Fatal("expected invalid username error")
	}
	id := contract.NewDeviceID()
	if _, err := Render([]Endpoint{{Username: contract.SIPUsername(id), MD5Cred: "not-hex"}}); err == nil {
		t.Fatal("expected invalid md5_cred error")
	}
}
