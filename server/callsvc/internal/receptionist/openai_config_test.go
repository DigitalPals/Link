package receptionist

import (
	"errors"
	"slices"
	"strings"
	"testing"
)

func TestLiveURLForVersion(t *testing.T) {
	got, err := LiveURLForVersion("")
	if err != nil || got != DefaultLiveURL {
		t.Fatalf("empty version: got (%q, %v), want %q", got, err, DefaultLiveURL)
	}
	for _, tc := range []struct {
		in      string
		wantVer string
		wantURL string
	}{
		{" v1 ", "v1", "wss://api.openai.com/v1/realtime"},
		{"v1", "v1", DefaultLiveURL},
	} {
		ver, err := NormalizeLiveAPIVersion(tc.in)
		if err != nil || ver != tc.wantVer {
			t.Errorf("NormalizeLiveAPIVersion(%q) = (%q, %v), want %q", tc.in, ver, err, tc.wantVer)
		}
		u, err := LiveURLForVersion(tc.in)
		if err != nil || u != tc.wantURL {
			t.Errorf("LiveURLForVersion(%q) = (%q, %v), want %q", tc.in, u, err, tc.wantURL)
		}
		if !strings.HasPrefix(u, "wss://"+LiveAPIHost+"/") {
			t.Errorf("URL %q left the fixed trusted host %s", u, LiveAPIHost)
		}
	}

	// Reject unknown API versions, mixed case, host overrides and path/query injections.
	for _, bad := range []string{
		"v2", "v1alpha", "v1beta",
		"V1ALPHA",
		"v1alpha/extra",
		"v1alpha?key=secret",
		"v1alpha#frag",
		"wss://evil.example/ws",
		"https://api.openai.com",
		"../v1beta",
		"v1alpha\nv1beta",
	} {
		if _, err := LiveURLForVersion(bad); !errors.Is(err, ErrInvalidLiveConfig) {
			t.Errorf("LiveURLForVersion(%q) = %v, want ErrInvalidLiveConfig", bad, err)
		}
		if _, err := NormalizeLiveAPIVersion(bad); !errors.Is(err, ErrInvalidLiveConfig) {
			t.Errorf("NormalizeLiveAPIVersion(%q) = %v, want ErrInvalidLiveConfig", bad, err)
		}
	}
}

func TestValidAndParseLiveModels(t *testing.T) {
	for _, good := range []string{
		"gpt-realtime-2.1",
		"gpt-realtime-2.1-mini",
		"gpt-realtime-2025-08-28",
		"gpt-realtime-test_exp",
		"test",
		"a",
		strings.Repeat("a", MaxLiveModelIDLength),
	} {
		if !ValidLiveModelID(good) {
			t.Errorf("ValidLiveModelID(%q) = false, want true", good)
		}
	}
	for _, bad := range []string{
		"",
		"models/gpt-realtime-2.1",
		"../gpt-realtime-2.1",
		"openai..4-live",
		"OpenAI-4-live",
		"-gpt-realtime-2.1",
		"gpt-realtime-2.1-",
		"gpt-realtime-2.1.",
		"gpt-realtime-2.1_",
		"4-live",
		"openai 4 live",
		"gpt-realtime-2.1?key=secret",
		"gpt-realtime-2.1#x",
		"gpt-realtime-2.1\nnext",
		"openai:4",
		strings.Repeat("a", MaxLiveModelIDLength+1),
	} {
		if ValidLiveModelID(bad) {
			t.Errorf("ValidLiveModelID(%q) = true, want false", bad)
		}
	}

	// Empty preserves defaults.
	if m, err := ParseLiveModels("  "); err != nil || m != nil {
		t.Fatalf("empty ParseLiveModels = (%v, %v), want (nil, nil)", m, err)
	}
	if !slices.Equal(EffectiveModels(nil), DefaultModels) {
		t.Fatalf("EffectiveModels(nil) = %v, want %v", EffectiveModels(nil), DefaultModels)
	}

	// Valid comma-separated list preserves order and trims spaces.
	got, err := ParseLiveModels(" gpt-realtime-test , gpt-realtime-2.1 , gpt-realtime-2.1-mini ")
	want := []string{"gpt-realtime-test", "gpt-realtime-2.1", "gpt-realtime-2.1-mini"}
	if err != nil || !slices.Equal(got, want) {
		t.Fatalf("ParseLiveModels = (%v, %v), want %v", got, err, want)
	}

	// Reject malformed lists, duplicates, invalid IDs and oversized lists.
	tooMany := []string{"m1", "m2", "m3", "m4", "m5", "m6", "m7", "m8", "m9"}
	for _, bad := range []string{
		",",
		"gpt-realtime-2.1,",
		",gpt-realtime-2.1",
		"gpt-realtime-2.1,,gpt-realtime-2.1-mini",
		"gpt-realtime-2.1,gpt-realtime-2.1",
		"models/gpt-realtime-2.1",
		"gpt-realtime-2.1,BAD",
		strings.Join(tooMany, ","),
	} {
		if _, err := ParseLiveModels(bad); !errors.Is(err, ErrInvalidLiveConfig) {
			t.Errorf("ParseLiveModels(%q) = %v, want ErrInvalidLiveConfig", bad, err)
		}
	}

	if err := ValidateLiveModels(tooMany); !errors.Is(err, ErrInvalidLiveConfig) {
		t.Errorf("ValidateLiveModels(tooMany) = %v, want ErrInvalidLiveConfig", err)
	}
	if err := ValidateLiveModels([]string{"gpt-realtime-2.1", "gpt-realtime-2.1"}); !errors.Is(err, ErrInvalidLiveConfig) {
		t.Errorf("ValidateLiveModels(dup) = %v, want ErrInvalidLiveConfig", err)
	}
	if err := ValidateLiveModels([]string{"models/gpt-realtime-2.1"}); !errors.Is(err, ErrInvalidLiveConfig) {
		t.Errorf("ValidateLiveModels(prefix) = %v, want ErrInvalidLiveConfig", err)
	}
}
