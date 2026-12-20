package sipconf

import (
	"crypto/sha256"
	"fmt"
	"net/netip"
	"os"
	"slices"
	"strings"
	"testing"
)

func TestGatewayDigestOnly(t *testing.T) {
	w := Writer{Path: t.TempDir() + "/voice.conf"}
	a, p := "pixel-"+strings.Repeat("b", 32), strings.Repeat("A", 43)
	ip := netip.MustParseAddr("192.168.10.5")
	if w.Gateway(ip, a, p) != nil {
		t.Fatal("write")
	}
	read := func() string {
		out, err := os.ReadFile(w.Path)
		if err != nil {
			t.Fatal(err)
		}
		return string(out)
	}
	out := read()
	if strings.Contains(out, p) || strings.Count(out, "permit=192.168.10.5/32") != 2 || strings.Contains(out, "type=registration") {
		t.Fatal("unsafe profile")
	}
	// Asterisk 22.12 validates both roles against the available digests,
	// even though only the Pixel registers.
	auth, _, _ := strings.Cut(out, "\n\n")
	fields := strings.Split(auth, "\n")
	digest := sha256.Sum256([]byte(a + ":link-gateway:" + p))
	for _, field := range []string{
		"[" + a + "-auth]", "type=auth", "auth_type=digest", "username=" + a, "realm=link-gateway",
		"supported_algorithms_uac=SHA-256", "supported_algorithms_uas=SHA-256",
		fmt.Sprintf("password_digest=SHA-256:%x", digest),
	} {
		if !slices.Contains(fields, field) {
			t.Fatal("incomplete SHA-256 authentication settings")
		}
	}
	if w.Gateway(ip, a+"\n", p) == nil || w.Gateway(ip, "", "") != nil || strings.Contains(read(), a) {
		t.Fatal("account not retired")
	}
}
