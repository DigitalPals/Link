package contract

import (
	"strings"
	"testing"
)

func TestNewIDsAreValidAndUnique(t *testing.T) {
	seen := map[string]bool{}
	for i := 0; i < 1000; i++ {
		c, d := NewCallID(), NewDeviceID()
		if !c.Valid() || !d.Valid() {
			t.Fatalf("invalid id %q %q", c, d)
		}
		if seen[string(c)] || seen[string(d)] {
			t.Fatal("duplicate id")
		}
		seen[string(c)], seen[string(d)] = true, true
	}
}

func TestIDValidation(t *testing.T) {
	bad := []string{
		"",
		"3F2C8A1E-7B4D-4C6E-9A1F-2B3C4D5E6F70", // uppercase
		"3f2c8a1e-7b4d-1c6e-9a1f-2b3c4d5e6f70", // version 1
		"3f2c8a1e-7b4d-4c6e-7a1f-2b3c4d5e6f70", // wrong variant
		"3f2c8a1e7b4d4c6e9a1f2b3c4d5e6f70",     // no dashes
		"3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f7g", // not hex
		"{3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f7}",
	}
	for _, s := range bad {
		if CallID(s).Valid() || DeviceID(s).Valid() {
			t.Errorf("%q accepted", s)
		}
	}
	if !testCall.Valid() {
		t.Error("fixture call id rejected")
	}
}

func TestSecretsFormats(t *testing.T) {
	tok := NewAPIToken()
	if !ValidAPITokenFormat(tok) || len(tok) != 48 || !strings.HasPrefix(tok, "lnkd_") {
		t.Errorf("api token %q", tok)
	}
	if NewAPIToken() == tok {
		t.Error("api tokens repeat")
	}
	for _, s := range []string{"", "lnkd_", tok[:47], tok + "A", "lnkx_" + tok[5:], tok[:20] + "!" + tok[21:]} {
		if ValidAPITokenFormat(s) {
			t.Errorf("api token %q accepted", s)
		}
	}
	pw := NewSIPPassword()
	if !ValidSIPPasswordFormat(pw) || len(pw) != 32 || strings.ContainsAny(pw, ";#=\"' ") {
		t.Errorf("sip password %q", pw)
	}
	jt := NewJoinToken()
	if !ValidJoinTokenFormat(jt) || len(jt) != 32 {
		t.Errorf("join token %q", jt)
	}
	for _, s := range []string{"", jt[:31], jt + "0", strings.ToUpper(jt), "zz" + jt[2:]} {
		if ValidJoinTokenFormat(s) && s != jt {
			t.Errorf("join token %q accepted", s)
		}
	}
}

func TestEnrollmentCodes(t *testing.T) {
	for i := 0; i < 200; i++ {
		c := NewEnrollmentCode()
		n, ok := NormalizeEnrollmentCode(c)
		if !ok || n != c {
			t.Fatalf("code %q does not normalise to itself", c)
		}
		f := FormatEnrollmentCode(c)
		if n2, ok := NormalizeEnrollmentCode(strings.ToLower(f)); !ok || n2 != c {
			t.Fatalf("display form %q does not normalise back", f)
		}
	}
	cases := map[string]string{
		"7KQ4-MZ2X-9TPH": "7KQ4MZ2X9TPH",
		"7kq4 mz2x 9tph": "7KQ4MZ2X9TPH",
		"OKQ4-MZ2X-9TPI": "0KQ4MZ2X9TP1", // O->0, I->1
		"lkq4-mz2x-9tpo": "1KQ4MZ2X9TP0", // l->1, o->0
		" 7KQ4MZ2X9TPH ": "7KQ4MZ2X9TPH",
	}
	for in, want := range cases {
		if got, ok := NormalizeEnrollmentCode(in); !ok || got != want {
			t.Errorf("NormalizeEnrollmentCode(%q) = %q, %v", in, got, ok)
		}
	}
	for _, in := range []string{"", "7KQ4-MZ2X-9TP", "7KQ4-MZ2X-9TPHX", "7KQ4-MZ2X-9TPU", "7KQ4_MZ2X_9TPH", "7KQ4-MZ2X-9TPÉ"} {
		if _, ok := NormalizeEnrollmentCode(in); ok {
			t.Errorf("%q accepted", in)
		}
	}
}

func TestHashSecret(t *testing.T) {
	tok := NewAPIToken()
	h := HashSecret(tok)
	if len(h) != 64 || strings.Contains(h, tok) {
		t.Fatalf("hash %q", h)
	}
	if !SecretMatches(tok, h) || SecretMatches(tok+"x", h) || SecretMatches("", h) {
		t.Fatal("SecretMatches")
	}
}
