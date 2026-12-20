package contract

import (
	"bytes"
	"encoding/json"
	"os"
	"regexp"
	"strings"
	"testing"
)

// outboundVectorsFile holds the NormalizeOutbound test vectors. The mobile
// apps read the same file, so all three versions of the number policy are
// checked against one table. Each vector is {"in", "want", "error"}: want is
// the canonical +31 number (or "1233", Odido voicemail) and error "", or
// want "" and error the number_* refusal. The vectors run in groups: allowed
// Dutch numbers in every written form (freephone 0800 and 1233 at the end of
// the group); emergency; premium rate; international; keypad codes, short
// codes and other domestic ranges; invalid input.
const outboundVectorsFile = "testdata/outbound_numbers.json"

type outboundVector struct {
	In    string    `json:"in"`
	Want  string    `json:"want"`
	Error ErrorCode `json:"error"`
}

func loadOutboundVectors(t *testing.T) []outboundVector {
	t.Helper()
	b, err := os.ReadFile(outboundVectorsFile)
	if err != nil {
		t.Fatal(err)
	}
	dec := json.NewDecoder(bytes.NewReader(b))
	dec.DisallowUnknownFields()
	var vs []outboundVector
	if err := dec.Decode(&vs); err != nil {
		t.Fatalf("%s: %v", outboundVectorsFile, err)
	}
	return vs
}

func TestNormalizeOutbound(t *testing.T) {
	cases := loadOutboundVectors(t)
	for _, c := range cases {
		got, err := NormalizeOutbound(c.In)
		if got != c.Want || err != c.Error {
			t.Errorf("NormalizeOutbound(%q) = %q, %q; want %q, %q", c.In, got, err, c.Want, c.Error)
		}
		if err != "" && err.HTTPStatus() != 422 {
			t.Errorf("refusal %s is not a 422", err)
		}
	}
}

// TestOutboundVectorsFile keeps the shared vectors file honest: well formed,
// every refusal code covered, and the awkward inputs still in it.
func TestOutboundVectorsFile(t *testing.T) {
	cases := loadOutboundVectors(t)
	seen := map[string]bool{}
	codes := map[ErrorCode]bool{}
	for _, c := range cases {
		if seen[c.In] {
			t.Errorf("duplicate vector %q", c.In)
		}
		seen[c.In] = true
		codes[c.Error] = true
		if (c.Want == "") == (c.Error == "") {
			t.Errorf("vector %q: exactly one of want and error must be set", c.In)
		}
		if c.Error != "" && !strings.HasPrefix(string(c.Error), "number_") {
			t.Errorf("vector %q: %q is not a number refusal", c.In, c.Error)
		}
	}
	for _, want := range []ErrorCode{"", ErrNumberInvalid, ErrNumberEmergency, ErrNumberPremium, ErrNumberInternational, ErrNumberNotAllowed} {
		if !codes[want] {
			t.Errorf("no vector with error %q", want)
		}
	}
	for _, in := range []string{
		"0612345678", "112", "", "0612345678\n",
		"\uff10\uff16\uff11\uff12\uff13\uff14\uff15\uff16\uff17\uff18", // full-width digits
		strings.Repeat("0", 33), // one over the 32-character cap
	} {
		if !seen[in] {
			t.Errorf("vector %q missing", in)
		}
	}
}

// Check canonical outputs independently of the normalization code.
const canonicalTarget = `^([+]31([1-7][0-9]{8}|8[58][0-9]{7}|800[0-9]{4,7})|1233)$`

func TestNormalizedNumbersAreCanonical(t *testing.T) {
	guard := regexp.MustCompile(canonicalTarget)
	allowed := 0
	for _, c := range loadOutboundVectors(t) {
		if c.Error != "" {
			continue
		}
		allowed++
		got, err := NormalizeOutbound(c.In)
		if err != "" {
			t.Fatalf("%q refused: %s", c.In, err)
		}
		if !guard.MatchString(got) {
			t.Errorf("%q -> %q is not a canonical dial target", c.In, got)
		}
	}
	if allowed < 20 {
		t.Fatalf("only %d allowed vectors", allowed)
	}
	for _, refused := range []string{"+31800123", "+3180012345678", "+31900123456", "12330", "+311233", "123"} {
		if guard.MatchString(refused) {
			t.Errorf("guard accepts %q", refused)
		}
	}
}

func TestRedactNumber(t *testing.T) {
	cases := map[string]string{
		"+31612345678": "+31*******78",
		"0612345678":   "061*****78",
		"+31201234567": "+31*******67",
		"":             "(none)",
		"anonymous":    "(withheld)",
		"Anonymous":    "(withheld)",
		"12345":        "*****",
		"112":          "***",
	}
	for in, want := range cases {
		if got := RedactNumber(in); got != want {
			t.Errorf("RedactNumber(%q) = %q, want %q", in, got, want)
		}
	}
}

func TestRedactNumberNeverLeaksTheMiddle(t *testing.T) {
	for _, n := range []string{"+31612345678", "+31201234567", "0031612345678", "0612345678", "+4930123456"} {
		r := RedactNumber(n)
		if len(r) != len(n) {
			t.Errorf("%q: redaction changes length", n)
		}
		// Any 4 consecutive digits of the original must not survive.
		for i := 0; i+4 <= len(n); i++ {
			if strings.Contains(r, n[i:i+4]) {
				t.Errorf("RedactNumber(%q) = %q leaks %q", n, r, n[i:i+4])
			}
		}
	}
}
