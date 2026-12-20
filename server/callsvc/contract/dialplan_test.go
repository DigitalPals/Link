package contract_test

import (
	"math/rand"
	"os"
	"regexp"
	"strings"
	"testing"

	client "github.com/DigitalPals/link/server/callsvc/contract"
	gateway "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
)

// Any additional entry point, including an include or a direct Dial, would
// bypass the device API's authorization and number checks.
func TestMobileDialplanIsJoinOnly(t *testing.T) {
	raw, err := os.ReadFile("../../asterisk/extensions.conf")
	if err != nil {
		t.Fatal(err)
	}
	if client.JoinDialplanPattern != "_attach." || strings.ContainsAny(client.JoinExtensionPrefix, "XxZzNn.![]-_") {
		t.Fatalf("unsafe Asterisk join pattern %q", client.JoinDialplanPattern)
	}
	var lines []string
	mobile := false
	for _, line := range strings.Split(string(raw), "\n") {
		line = strings.TrimSpace(line)
		switch {
		case line == "", strings.HasPrefix(line, ";"):
		case strings.HasPrefix(line, "["):
			mobile = line == "[from-mobile]"
		case mobile:
			lines = append(lines, line)
		}
	}
	want := []string{
		"exten => " + client.JoinDialplanPattern + ",1,Set(JITTERBUFFER(adaptive)=300,1000,40)",
		"same => n,Stasis(" + client.StasisApp + ",join)",
		"same => n,Hangup(21)",
	}
	if strings.Join(lines, "\n") != strings.Join(want, "\n") {
		t.Fatalf("unexpected [from-mobile] routes: %q", lines)
	}
	ext := client.JoinExtension(client.NewJoinToken())
	if !strings.HasPrefix(ext, client.JoinExtensionPrefix) || len(ext) <= len(client.JoinExtensionPrefix) || gateway.DialTarget(ext) {
		t.Fatal("join token must match only the mobile entry point")
	}
}

// Check the number rules independently against national, +31 and 0031
// forms. Only canonical values may pass through the Pixel Request-URI.
func TestPixelDialTargets(t *testing.T) {
	corpus := []string{"112", "911", "+31112", "0031112", "0900123", "0900", "+31900", "*21#", "#31#", "1", "12", "+", "00",
		"1233", "12330", "123", "+311233", "00311233", "01233"}
	prefixes := []string{"0", "06", "01", "07", "08", "085", "088", "0800", "084", "09", "0900", "0906", "0909", "097",
		"+31", "+316", "+3185", "+31800", "+31900", "+49", "0031", "00316", "003190", "0031800", "0049", "1", "11", "12",
		"123", "1233", "*", "#", "+3"}
	rng := rand.New(rand.NewSource(20261210))
	for i := 0; i < 20000; i++ {
		p := prefixes[rng.Intn(len(prefixes))]
		n := rng.Intn(13)
		var b strings.Builder
		b.WriteString(p)
		for j := 0; j < n; j++ {
			b.WriteByte(byte('0' + rng.Intn(10)))
		}
		corpus = append(corpus, b.String())
	}

	national := regexp.MustCompile(`^(0|[+]31|0031)([1-7][0-9]{8}|8[58][0-9]{7}|800[0-9]{4,7})$`)
	for _, raw := range corpus {
		want := ""
		if m := national.FindStringSubmatch(raw); m != nil {
			want = "+31" + m[2]
		} else if raw == "1233" {
			want = raw
		}
		got, code := client.NormalizeOutbound(raw)
		if got != want || (code == "") != (want != "") {
			t.Errorf("NormalizeOutbound(%q) = %q, %q, want %q", raw, got, code, want)
		}
		if gateway.DialTarget(raw) != (want != "" && raw == want) || (want != "" && !gateway.DialTarget(want)) {
			t.Errorf("unexpected Pixel target decision for %q -> %q", raw, want)
		}
	}
}
