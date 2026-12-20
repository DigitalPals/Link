package contract

import (
	"strings"
	"testing"
)

func TestSIPUsernameRoundTrip(t *testing.T) {
	for i := 0; i < 100; i++ {
		id := NewDeviceID()
		u := SIPUsername(id)
		if len(u) != 36 || !strings.HasPrefix(u, "dev-") || strings.Count(u, "-") != 1 {
			t.Fatalf("username %q", u)
		}
		back, ok := DeviceIDFromSIPUsername(u)
		if !ok || back != id {
			t.Fatalf("round trip %q -> %q", id, back)
		}
	}
	for _, u := range []string{"", "dev-", "link-gateway", "unknown-client", "dev-9b1e4c2a5d3f4a6b8c7d1e2f3a4b5c6", "dev-9B1E4C2A5D3F4A6B8C7D1E2F3A4B5C6D"} {
		if _, ok := DeviceIDFromSIPUsername(u); ok {
			t.Errorf("%q accepted", u)
		}
	}
}

func TestJoinExtension(t *testing.T) {
	tok := NewJoinToken()
	ext := JoinExtension(tok)
	if got, ok := ParseJoinExtension(ext); !ok || got != tok {
		t.Fatalf("ParseJoinExtension(%q) = %q, %v", ext, got, ok)
	}
	// A join extension must never be mistaken for a dialled number.
	if _, refusal := NormalizeOutbound(ext); refusal == "" {
		t.Fatal("join extension accepted as a phone number")
	}
	for _, bad := range []string{"", "attach", "attachxyz", "0612345678", "attach" + strings.ToUpper(tok), "ATTACH" + tok, "attach-" + tok, "link-join-" + tok, "attach" + tok + "0"} {
		if _, ok := ParseJoinExtension(bad); ok {
			t.Errorf("%q accepted", bad)
		}
	}
	// Only lowercase letters and digits: valid in a SIP user part and in an
	// Asterisk extension without escaping.
	for _, c := range ext {
		if !(c >= 'a' && c <= 'z' || c >= '0' && c <= '9') {
			t.Fatalf("extension %q has %q", ext, c)
		}
	}
}

const testPin = "EXAMPLEonlyEXAMPLEonlyEXAMPLEonlyEXAMPLEonl"

func TestEnrollURIRoundTrip(t *testing.T) {
	info := EnrollInfo{APIBaseURL: "https://10.42.0.40:8443", Code: NewEnrollmentCode(), SPKIPin: testPin}
	s, err := BuildEnrollURI(info)
	if err != nil {
		t.Fatal(err)
	}
	if !strings.HasPrefix(s, "link://enroll?") {
		t.Fatalf("uri %q", s)
	}
	back, err := ParseEnrollURI(s)
	if err != nil || back != info {
		t.Fatalf("round trip: %+v %v", back, err)
	}
	// A display-form code in the URI is accepted and normalised.
	s2 := strings.Replace(s, "code="+info.Code, "code="+FormatEnrollmentCode(info.Code), 1)
	if back, err := ParseEnrollURI(s2); err != nil || back.Code != info.Code {
		t.Fatalf("display-form code: %+v %v", back, err)
	}
}

func TestEnrollURIRejects(t *testing.T) {
	good := EnrollInfo{APIBaseURL: "https://10.42.0.40:8443", Code: "7KQ4MZ2X9TPH", SPKIPin: testPin}
	bad := map[string]func(*EnrollInfo){
		"http":         func(i *EnrollInfo) { i.APIBaseURL = "http://10.42.0.40:8443" },
		"no port":      func(i *EnrollInfo) { i.APIBaseURL = "https://10.42.0.40" },
		"path":         func(i *EnrollInfo) { i.APIBaseURL = "https://10.42.0.40:8443/v1" },
		"userinfo":     func(i *EnrollInfo) { i.APIBaseURL = "https://u:p@10.42.0.40:8443" },
		"query":        func(i *EnrollInfo) { i.APIBaseURL = "https://10.42.0.40:8443?x=1" },
		"code":         func(i *EnrollInfo) { i.Code = "short" },
		"pin length":   func(i *EnrollInfo) { i.SPKIPin = testPin[:42] },
		"pin alphabet": func(i *EnrollInfo) { i.SPKIPin = testPin[:42] + "=" },
	}
	for name, mutate := range bad {
		i := good
		mutate(&i)
		if _, err := BuildEnrollURI(i); err == nil {
			t.Errorf("%s: built", name)
		}
	}
	for _, s := range []string{
		"https://enroll?v=1",
		"link://other?v=1",
		"link://enroll?v=2&api=https%3A%2F%2F10.42.0.40%3A8443&code=7KQ4MZ2X9TPH&pin=" + testPin,
		"link://enroll?v=1&api=https%3A%2F%2F10.42.0.40%3A8443&code=nope&pin=" + testPin,
		"%zz",
	} {
		if _, err := ParseEnrollURI(s); err == nil {
			t.Errorf("%q parsed", s)
		}
	}
}
