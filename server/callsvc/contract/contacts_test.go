package contract

import (
	"bytes"
	"encoding/json"
	"os"
	"testing"
)

// contactVectorsFile holds the ContactKey test vectors. The Kotlin and Swift
// ports of the contact number key read the same file. Each vector is
// {"in", "key"}: key is the expected key, or null when the input has no key.
// Strings use \u escapes so the invisible characters stay visible.
const contactVectorsFile = "testdata/contact_numbers.json"

type contactVector struct {
	In  string  `json:"in"`
	Key *string `json:"key"`
}

func loadContactVectors(t *testing.T) []contactVector {
	t.Helper()
	b, err := os.ReadFile(contactVectorsFile)
	if err != nil {
		t.Fatal(err)
	}
	dec := json.NewDecoder(bytes.NewReader(b))
	dec.DisallowUnknownFields()
	var vs []contactVector
	if err := dec.Decode(&vs); err != nil {
		t.Fatalf("%s: %v", contactVectorsFile, err)
	}
	return vs
}

func TestContactKey(t *testing.T) {
	vs := loadContactVectors(t)
	seen := map[string]bool{}
	none := 0
	for _, v := range vs {
		if seen[v.In] {
			t.Errorf("duplicate vector %q", v.In)
		}
		seen[v.In] = true
		got, ok := ContactKey(v.In)
		switch {
		case v.Key == nil:
			none++
			if ok {
				t.Errorf("ContactKey(%q) = %q, want no key", v.In, got)
			}
		case !ok || got != *v.Key:
			t.Errorf("ContactKey(%q) = %q, %v; want %q", v.In, got, ok, *v.Key)
		default:
			// A key is its own key.
			if again, ok := ContactKey(got); !ok || again != got {
				t.Errorf("ContactKey(%q) = %q, not stable", got, again)
			}
		}
	}
	if len(vs) < 40 || none < 10 {
		t.Errorf("%d vectors, %d without a key: the file lost coverage", len(vs), none)
	}
	for _, in := range []string{"tel:+31612345678", "06 1234 5678", "06 12 34 56 78", "‪+31 6 12345678‬",
		"+31 (0)6 12345678", "1233", "112", "Odido", "０６１２３４５６７８"} {
		if !seen[in] {
			t.Errorf("vector %q missing", in)
		}
	}
}

// TestContactKeyAgreesWithDialPolicy: every number Link dials or shows in
// canonical form has itself as key, and every way of writing an allowed
// number has the same key as the number NormalizeOutbound makes of it, so
// a contact saved in any of those forms matches.
func TestContactKeyAgreesWithDialPolicy(t *testing.T) {
	for _, v := range loadOutboundVectors(t) {
		if v.Error != "" {
			continue
		}
		if got, ok := ContactKey(v.In); !ok || got != v.Want {
			t.Errorf("ContactKey(%q) = %q, %v; NormalizeOutbound gives %q", v.In, got, ok, v.Want)
		}
	}
	for _, peer := range []string{NormalizeInboundPeer("+31612345678"), NormalizeInboundPeer("0612345678"), NormalizeInboundPeer("08001234")} {
		if got, ok := ContactKey(peer); !ok || got != peer {
			t.Errorf("ContactKey(SMS peer %q) = %q, %v", peer, got, ok)
		}
	}
}
