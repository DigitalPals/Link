package contract

import (
	"bytes"
	"testing"
)

func TestMediaDialog(t *testing.T) {
	m := message[MediaReady](t, "media")
	if m.Dialog != MediaDialog("3b2f6c1e-8d4a-4f7b-9c2e-5a1d0e6f7b8c") || m.Binding != message[Poll](t, "poll").Binding || MediaDialog("").Valid() {
		t.Fatal("bad dialog")
	}
	raw := fixture(t, "media.json")
	if _, err := Decode[MediaReady](bytes.Replace(raw, []byte(m.Dialog), []byte("bad"), 1)); err == nil {
		t.Fatal("malformed notification")
	}
}

func TestMediaFault(t *testing.T) {
	r := message[Report](t, "report-call")
	for _, f := range []string{"audio", "network"} {
		r.Call.Fault = f
		raw, err := Encode(r)
		parsed, bad := Decode[Report](raw)
		if err != nil || bad != nil || parsed.Call.Fault != f {
			t.Fatal("fault not preserved")
		}
	}
	r.Call.Fault = "private"
	if _, err := Encode(r); err == nil {
		t.Fatal("accepted free text")
	}
}
