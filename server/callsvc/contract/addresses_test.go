package contract

import (
	"encoding/json"
	"os"
	"strings"
	"testing"
)

type serverAddressVectors struct {
	Cases []struct {
		Input   string  `json:"input"`
		Address *string `json:"address"`
		Kind    *string `json:"kind"`
	} `json:"cases"`
}

func TestServerAddressVectors(t *testing.T) {
	raw, err := os.ReadFile("testdata/server_addresses.json")
	if err != nil {
		t.Fatal(err)
	}
	var v serverAddressVectors
	if err := json.Unmarshal(raw, &v); err != nil {
		t.Fatal(err)
	}
	if len(v.Cases) < 10 {
		t.Fatalf("only %d cases", len(v.Cases))
	}
	for _, c := range v.Cases {
		got, err := NormalizeServerAddress(c.Input)
		if c.Address == nil {
			if err == nil {
				t.Errorf("%q: accepted as %q, want refused", c.Input, got)
			}
			continue
		}
		if err != nil || got != *c.Address {
			t.Errorf("%q: got %q, %v; want %q", c.Input, got, err, *c.Address)
			continue
		}
		if kind := ServerAddressKind(got); c.Kind == nil || string(kind) != *c.Kind {
			t.Errorf("%q: kind %q, want %v", c.Input, kind, c.Kind)
		}
	}
}

func TestServerAddressListKeepsOrderDropsDuplicatesAndLoopback(t *testing.T) {
	got, err := ServerAddressList("https://10.42.0.66:8443", []string{
		"https://100.101.102.103:8443", "https://DEMO-pbx.tail1234.ts.net:8443/", "https://10.42.0.66:8443/",
	})
	if err != nil {
		t.Fatal(err)
	}
	want := "https://10.42.0.66:8443 https://100.101.102.103:8443 https://demo-pbx.tail1234.ts.net:8443"
	if strings.Join(got, " ") != want {
		t.Fatalf("got %v, want %s", got, want)
	}
	// A main address the phones can't use (loopback while no LAN was found,
	// or a plain LAN name) is left out; the others still count.
	got, err = ServerAddressList("https://127.0.0.1:8443", []string{"https://100.101.102.103:8443"})
	if err != nil || strings.Join(got, " ") != "https://100.101.102.103:8443" {
		t.Fatalf("loopback main: %v %v", got, err)
	}
	got, err = ServerAddressList("https://demo-pbx:8443", nil)
	if err != nil || len(got) != 0 {
		t.Fatalf("plain name main: %v %v", got, err)
	}
	// Another address that isn't a home or Tailscale address is a setup error.
	if _, err := ServerAddressList("https://10.42.0.66:8443", []string{"https://8.8.8.8:8443"}); err == nil {
		t.Fatal("public address accepted")
	}
	if _, err := ServerAddressList("https://10.42.0.66:8443", []string{"https://127.0.0.1:8443"}); err == nil {
		t.Fatal("loopback extra address accepted")
	}
	many := []string{}
	for _, h := range []string{"10.42.0.1", "10.42.0.2", "10.42.0.3", "10.42.0.4", "10.42.0.5", "10.42.0.6", "10.42.0.7", "10.42.0.8"} {
		many = append(many, "https://"+h+":8443")
	}
	if _, err := ServerAddressList("https://10.42.0.66:8443", many); err == nil {
		t.Fatalf("more than %d addresses accepted", MaxServerAddresses)
	}
}
