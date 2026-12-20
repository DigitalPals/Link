package gateway

import (
	"encoding/json"
	"os"
	"strings"
	"testing"
	"time"

	client "github.com/DigitalPals/link/server/callsvc/contract"
	c "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
)

func TestPrivateMediaSignal(t *testing.T) {
	r := newRig(t)
	r.pair()
	v := &Voice{Slot: r.Slot, source: &fakeSource{"192.168.10.5:32000", "one"}, publish: func(string, string) error { return nil }}
	if err := v.attach(); err != nil {
		t.Fatal(err)
	}
	r.admin("calls on")
	poll := wire(c.Poll{Binding: r.claim.Binding})
	pixel := newPixelHTTP(r)
	resp := pixel.post(c.PollPath, poll, 200, reads("charge-limit,media"))
	ch, err := c.Decode[c.Challenge](resp.Body.Bytes())
	if err != nil || !strings.Contains(","+resp.Header().Get(c.AcceptsHeader)+",", ",media,") {
		t.Fatal("poll")
	}
	r.report(ready(ch), c.Routes{Calls: true})
	if !v.MediaSignals() || !v.VoiceHealthy() {
		t.Fatal("missing capability or health")
	}
	m := c.MediaReady{Binding: r.claim.Binding, Dialog: randomToken()}
	calls := 0
	r.OnMediaReady(func(d c.Token) bool { calls++; return v.MediaSignals() && d == m.Dialog })
	r.request(c.MediaPath, randomToken(), wire(m), 401)
	r.request(c.MediaPath, r.claim.Credential, wire(c.MediaReady{Binding: randomToken(), Dialog: m.Dialog}), 401)
	r.request(c.MediaPath, r.claim.Credential, []byte("{}"), 400)
	r.request(c.MediaPath, r.claim.Credential, wire(c.MediaReady{Binding: m.Binding, Dialog: randomToken()}), 409)
	pixel.post(c.MediaPath, wire(m), 202)
	if calls != 2 || !v.VoiceHealthy() {
		t.Fatal("credential check, route interference or readiness")
	}
	r.ticks += c.ReportTTL
	if v.VoiceHealthy() {
		t.Fatal("stale report")
	}
	r.report(ready(r.poll(200)), c.Routes{Calls: true})
	if v.MediaSignals() {
		t.Fatal("stale negotiation")
	}
	h := handler{slot: r.Slot}
	for range 60 {
		if !h.allow(c.MediaPath) {
			t.Fatal("early throttle")
		}
	}
	if h.allow(c.MediaPath) || !h.allow(c.PollPath) {
		t.Fatal("readiness exhausted polling budget")
	}
}

func handsetFixture(t *testing.T) client.CallQuality {
	t.Helper()
	raw, err := os.ReadFile("../../api/fixtures/call_quality.json")
	var q client.CallQuality
	if err != nil || json.Unmarshal(raw, &q) != nil {
		t.Fatal("fixture")
	}
	return q
}

func TestHandsetReports(t *testing.T) {
	q := handsetFixture(t)
	q.End = "network"
	for _, early := range []bool{false, true} {
		r := newRig(t)
		r.pair()
		ref := &QualityRef{pairGeneration: r.pairGeneration}
		send := func() { r.RecordHandset(ref, client.PlatformIOS, q) }
		if early {
			send()
		}
		r.RecordCall(LinkCallTiming{Direction: c.CallDirIn, EndReason: string(client.EndCompleted), EndedAt: r.now(), EndedElapsed: time.Second, QualityRef: ref, Termination: "normal"})
		send()
		r.RecordHandset(ref, client.PlatformAndroid, q)
		entry := r.timing.entries[0]
		if entry.termination() != "network" || entry.link.Handset.Platform != client.PlatformIOS {
			t.Fatal("missing or overwritten quality")
		}
		if out := r.admin("timing"); !strings.Contains(out, "rx_loss_pct") || strings.Contains(out, "QualityRef") {
			t.Fatal("quality readout")
		}
		entry.pixel = &c.CallReport{Fault: "audio"}
		if entry.termination() != "audio" {
			t.Fatal("missed Pixel fault")
		}
		entry.link.Termination = "gateway"
		if entry.termination() != "gateway" {
			t.Fatal("lost service cause")
		}
	}
}

func TestReplacedPairingRejectsPendingTeardown(t *testing.T) {
	r := newRig(t)
	r.pair()
	v := &Voice{Slot: r.Slot, source: &fakeSource{"192.168.10.5:32000", "one"}, publish: func(string, string) error { return nil }}
	if err := v.attach(); err != nil {
		t.Fatal(err)
	}
	r.admin("calls on")
	r.report(ready(r.poll(200)), c.Routes{Calls: true})
	line, ok := v.Admit()
	if !ok {
		t.Fatal("admission")
	}
	ref := line.NewQualityRef()
	r.admin("revoke")
	r.pair()
	r.RecordHandset(ref, client.PlatformIOS, handsetFixture(t))
	r.RecordCall(LinkCallTiming{QualityRef: ref, Direction: c.CallDirIn, EndedAt: r.clock, EndReason: string(client.EndCompleted)})
	if ref.report != nil || len(r.timing.entries) != 0 {
		t.Fatal("previous pairing restored timing")
	}
}
