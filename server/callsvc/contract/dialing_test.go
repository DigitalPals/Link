package contract

import (
	"bytes"
	"encoding/json"
	"os"
	"testing"
)

func TestDialingProfiles(t *testing.T) {
	b, err := os.ReadFile("testdata/dialing_profiles.json")
	if err != nil {
		t.Fatal(err)
	}
	// Incoming is what the Gateway reports for a newly presented caller
	// or SMS sender. The original national digits still fail outbound.
	type profileVector struct {
		outboundVector
		Incoming string `json:"incoming"`
	}
	profiles := map[DialingProfile][]profileVector{}
	dec := json.NewDecoder(bytes.NewReader(b))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&profiles); err != nil {
		t.Fatal(err)
	}
	if len(profiles) != 3 || dialingProfile("", false) != NLOdido {
		t.Fatal("expected three profiles and the legacy default")
	}
	for _, p := range []DialingProfile{NLOdido, NLGeneric, BEGeneric} {
		if dialingProfile(string(p), true) != p || len(profiles[p]) == 0 {
			t.Fatalf("missing profile %q", p)
		}
		for i, v := range profiles[p] {
			got, code := p.NormalizeOutbound(v.In)
			if (v.Want == "") == (v.Error == "") || got != v.Want || code != v.Error {
				t.Errorf("%s vector %d: unexpected result (%s)", p, i, code)
			}
			if code == "" {
				if again, refusal := p.NormalizeOutbound(got); again != got || refusal != "" {
					t.Errorf("%s vector %d: non-canonical", p, i)
				}
			}
			if v.Incoming != "" {
				reply, refusal := p.NormalizeOutbound(v.Incoming)
				if code != ErrNumberNotAllowed || refusal != "" || reply != v.Incoming {
					t.Errorf("%s vector %d: only the canonical incoming number should allow a reply", p, i)
				}
			}
		}
	}
	for _, invalid := range []string{"", "be-odido", "BE", "nl-odido ", "all"} {
		if dialingProfile(invalid, true) != "" {
			t.Fatal("accepted unknown setting")
		}
		for _, raw := range []string{"1233", "+31612345678", "+32470123456"} {
			if _, code := DialingProfile(invalid).NormalizeOutbound(raw); code == "" {
				t.Fatal("unknown selection allowed a destination")
			}
		}
	}
}

func TestGenericNLOnlyRemovesVoicemail(t *testing.T) {
	for i, v := range loadOutboundVectors(t) {
		want, code := v.Want, v.Error
		if want == OdidoVoicemail {
			want, code = "", ErrNumberNotAllowed
		}
		if got, err := NLGeneric.NormalizeOutbound(v.In); got != want || err != code {
			t.Errorf("nl-generic differs on legacy vector %d", i)
		}
	}
}
