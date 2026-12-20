package gateway

import (
	"bytes"
	"encoding/json"
	"fmt"
	"log/slog"
	"strings"
	"testing"
	"time"

	c "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
)

// watched is a paired Gateway with calls through the Pixel switched on, a
// fake Asterisk contact and the watch's log in a buffer.
type watched struct {
	*rig
	source *fakeSource
	voice  *Voice
	out    bytes.Buffer
}

func newWatched(t *testing.T) *watched {
	w := &watched{rig: newRig(t), source: &fakeSource{"192.168.10.5:32000", "one"}}
	w.voice = &Voice{Slot: w.Slot, source: w.source, publish: (&asterisk{}).publish}
	w.mu.Lock()
	err := w.voice.attach()
	w.watch.log = slog.New(slog.NewJSONHandler(&w.out, nil))
	w.mu.Unlock()
	if err != nil {
		t.Fatal(err)
	}
	w.pair()
	w.admin("calls on")
	return w
}

// step moves both of Link's clocks on, then steps the watch as the
// listener's ticker does, and answers what it sees.
func (w *watched) step(d time.Duration) Health {
	w.ticks += d
	w.clock = w.clock.Add(d)
	w.mu.Lock()
	defer w.mu.Unlock()
	w.watchStep()
	return w.watch.health
}

// steps steps the watch every 10 s for d.
func (w *watched) steps(d time.Duration) {
	for range d / (10 * time.Second) {
		w.step(10 * time.Second)
	}
}

// send has the Pixel poll and answer: all ready unless edit says otherwise.
func (w *watched) send(clock *c.Clock, edit func(*c.Report)) {
	w.Helper()
	report := ready(w.poll(200))
	report.Clock = clock
	if edit != nil {
		edit(&report)
	}
	w.request(c.ReportPath, w.claim.Credential, wire(report), 200)
}

// events are the watch's log lines as "LEVEL state key=value…", in order.
func (w *watched) events() []string {
	out := []string{}
	for _, line := range strings.Split(strings.TrimSpace(w.out.String()), "\n") {
		if line == "" {
			continue
		}
		var e map[string]any
		if json.Unmarshal([]byte(line), &e) != nil {
			w.Fatalf("log line %s", line)
		}
		text := fmt.Sprint(e["level"])
		if h, ok := e["gateway_calls"]; ok {
			text += " " + fmt.Sprint(h)
		} else {
			text += " " + fmt.Sprint(e["msg"])
		}
		if v, ok := e["seconds"].(float64); ok {
			text += fmt.Sprintf(" dip=%ds", int64(v))
		}
		for _, key := range []string{"bad_for", "down_for", "pixel_asleep", "pixel_off_wifi"} {
			switch v := e[key].(type) {
			case float64:
				text += fmt.Sprintf(" %s=%s", key, time.Duration(v))
			case string:
				text += fmt.Sprintf(" %s=%s", key, v)
			}
		}
		out = append(out, text)
	}
	return out
}

func (w *watched) expect(want ...string) {
	w.Helper()
	if got := w.events(); strings.Join(got, "\n") != strings.Join(want, "\n") {
		w.Fatalf("events\n%s\nwant\n%s", strings.Join(got, "\n"), strings.Join(want, "\n"))
	}
}

type pixelJSON struct {
	Elapsed int64 `json:"elapsed_s"`
	Awake   int64 `json:"awake_s"`
	Asleep  int64 `json:"asleep_s"`
	OffWifi int64 `json:"off_wifi_s"`
}

type readout struct {
	Health   Health           `json:"health"`
	For      int64            `json:"for_s"`
	Clock    bool             `json:"pixel_clock"`
	Seconds  map[Health]int64 `json:"seconds"`
	Alerts   int              `json:"alerts"`
	Dips     int              `json:"dips"`
	Pixel    *pixelJSON       `json:"pixel"`
	Warnings []struct {
		Reason Health     `json:"reason"`
		Since  time.Time  `json:"since"`
		Down   int64      `json:"down_s"`
		Open   bool       `json:"open"`
		Pixel  *pixelJSON `json:"pixel"`
	} `json:"warnings"`
	RecentDips []struct {
		Reason Health    `json:"reason"`
		Since  time.Time `json:"since"`
		Down   int64     `json:"down_s"`
	} `json:"recent_dips"`
	Hours []struct {
		Start   time.Time        `json:"start"`
		Seconds map[Health]int64 `json:"seconds"`
		Alerts  int              `json:"alerts"`
		Dips    int              `json:"dips"`
		Pixel   *pixelJSON       `json:"pixel"`
	} `json:"hours"`
}

func (w *watched) read() readout {
	w.Helper()
	raw := w.admin("watch")
	var out readout
	if json.Unmarshal([]byte(raw), &out) != nil || strings.Contains(raw, string(w.claim.Binding)) ||
		strings.Contains(raw, string(w.claim.Credential)) || strings.Contains(raw, "pixel-") || strings.Contains(raw, "192.168") {
		w.Fatalf("invalid watch readout %s", raw)
	}
	return out
}

// clock is the Pixel's clock after it was awake for awake and asleep for asleep, off Wi-Fi for off.
func advance(clock *c.Clock, awake, asleep, off time.Duration) *c.Clock {
	next := *clock
	next.ElapsedMs += (awake + asleep).Milliseconds()
	next.AwakeMs += awake.Milliseconds()
	next.OffWifiMs += off.Milliseconds()
	*clock = next
	return &next
}

func TestWatchNamesWhyCallsCantGoThroughThePixel(t *testing.T) {
	w := newWatched(t)
	if h := w.step(0); h != HealthMissing {
		t.Fatalf("no report yet: %s", h)
	}
	for _, tc := range []struct {
		name string
		edit func(*c.Report)
		want Health
	}{
		{"ready", nil, HealthReady},
		{"no SIM", func(r *c.Report) { r.Selection = c.Missing }, HealthCellular},
		{"no mobile service", func(r *c.Report) { r.Network = c.Unavailable }, HealthCellular},
		{"cellular before SIP", func(r *c.Report) { r.Network, r.IncomingSIP = c.Unavailable, c.Unavailable }, HealthCellular},
		{"SIM not checked", func(r *c.Report) { r.Selection = c.Unverified }, HealthUnknown},
		{"service not known", func(r *c.Report) { r.Network = c.Unknown }, HealthUnknown},
		{"phone permission", func(r *c.Report) { r.Network = c.NeedsPermission }, HealthPixel},
		{"not signed in for calls", func(r *c.Report) { r.IncomingSIP = c.Unavailable }, HealthSIP},
		{"sign-in not known", func(r *c.Report) { r.IncomingSIP = c.Unknown }, HealthUnknown},
		{"sign-in permission", func(r *c.Report) { r.IncomingSIP = c.NeedsPermission }, HealthPixel},
		{"no call audio", func(r *c.Report) { r.Audio = c.Unavailable }, HealthPixel},
		{"audio not known", func(r *c.Report) { r.Audio = c.Unknown }, HealthUnknown},
		{"audio before unlock", func(r *c.Report) { r.Audio = c.NeedsUnlock }, HealthPixel},
		{"texts down only", func(r *c.Report) { r.SMS = c.Unavailable }, HealthReady},
		{"ready again", nil, HealthReady},
	} {
		w.ticks += 10 * time.Second
		w.send(nil, tc.edit)
		if h := w.step(0); h != tc.want {
			t.Errorf("%s: %s, want %s", tc.name, h, tc.want)
		}
	}
	// The Pixel reports it is ready, but Asterisk has no contact from it.
	w.source.peer = ""
	w.send(nil, nil)
	if h := w.step(0); h != HealthSIP {
		t.Fatalf("lost contact: %s", h)
	}
	w.source.peer = "192.168.10.5:32000"
	w.send(nil, nil)
	if h := w.step(0); h != HealthReady {
		t.Fatalf("contact back: %s", h)
	}
	// Reports stop: the last one expires with no one asking, by the time.
	if h := w.step(c.ReportTTL - time.Second); h != HealthReady {
		t.Fatalf("before the deadline: %s", h)
	}
	if h := w.step(time.Second); h != HealthStale {
		t.Fatalf("silent expiry: %s", h)
	}
	// The watch never closes or opens a route itself.
	w.send(nil, nil)
	if w.step(0) != HealthReady || !w.Routes().Calls {
		t.Fatal("watch changed the route")
	}
	// A failed exchange ends the report at once.
	w.request(c.ReportPath, w.claim.Credential, []byte("{}"), 400)
	if h := w.step(0); h != HealthStale {
		t.Fatalf("failed report: %s", h)
	}
	// Link's own side: Asterisk lacks the Pixel's account, as after a
	// failed reload at start-up.
	w.mu.Lock()
	w.voice.provisioned = false
	w.mu.Unlock()
	if h := w.step(0); h != HealthLink {
		t.Fatalf("no SIP account: %s", h)
	}
	w.mu.Lock()
	w.voice.provisioned = true
	w.mu.Unlock()
	// Not watched without calls through the Pixel.
	w.admin("calls off")
	if h := w.step(0); h != HealthOff {
		t.Fatalf("calls off: %s", h)
	}
	w.admin("calls on")
	if h := w.step(0); h != HealthStale {
		t.Fatalf("calls on again before a report: %s", h)
	}
	w.admin("revoke")
	if h := w.step(0); h != HealthOff {
		t.Fatalf("no pairing: %s", h)
	}
	// A new pairing hasn't reported yet.
	w.pair()
	w.admin("calls on")
	if h := w.step(0); h != HealthMissing {
		t.Fatalf("new pairing: %s", h)
	}
	r := newRig(t)
	r.pair()
	r.admin("calls on")
	r.sip = true
	r.report(ready(r.poll(200)), c.Routes{Calls: true})
	if r.health() != HealthOff {
		t.Fatal("watched calls that don't go through the Pixel")
	}
}

// Reports stop with no one asking: one warning a minute after the last
// report expired, however long it lasts and however often the owner looks,
// and one "again" a minute after calls work again, with the Pixel's own
// account of the time between.
func TestWatchWarnsOnceWhenReportsStopAndOnceWhenTheyReturn(t *testing.T) {
	w := newWatched(t)
	start := w.clock
	pixel := c.Clock{ElapsedMs: 3_600_000, AwakeMs: 1_800_000}
	w.send(advance(&pixel, 0, 0, 0), nil)
	if w.step(0) != HealthReady {
		t.Fatal("not ready")
	}
	w.steps(80 * time.Second)
	w.expect()
	w.steps(10 * time.Second)
	w.expect("WARN stale bad_for=1m0s")
	w.steps(510 * time.Second)
	for range 3 {
		w.read()
	}
	w.expect("WARN stale bad_for=1m0s")
	r := w.read()
	if r.Health != HealthStale || r.For != 570 || r.Alerts != 1 || r.Dips != 0 || len(r.Warnings) != 1 {
		t.Fatalf("readout during the outage %+v", r)
	}
	if e := r.Warnings[0]; e.Reason != HealthStale || !e.Open || e.Down != 570 || !e.Since.Equal(start.Add(30*time.Second).Truncate(time.Second)) || e.Pixel == nil {
		t.Fatalf("open warning %+v", e)
	}
	// Back on home Wi-Fi: it was off it for 9.5 minutes and awake all along.
	w.send(advance(&pixel, 600*time.Second, 0, 570*time.Second), nil)
	if w.step(0) != HealthReady {
		t.Fatal("not ready again")
	}
	for range 5 {
		w.step(10 * time.Second)
		w.send(advance(&pixel, 10*time.Second, 0, 0), nil)
	}
	w.step(9 * time.Second)
	w.expect("WARN stale bad_for=1m0s")
	w.step(time.Second)
	w.expect("WARN stale bad_for=1m0s", "INFO stale down_for=9m30s pixel_asleep=0s pixel_off_wifi=9m30s")
	for range 60 {
		w.step(10 * time.Second)
		w.send(advance(&pixel, 10*time.Second, 0, 0), nil)
	}
	w.expect("WARN stale bad_for=1m0s", "INFO stale down_for=9m30s pixel_asleep=0s pixel_off_wifi=9m30s")
	r = w.read()
	if r.Health != HealthReady || r.Alerts != 1 || len(r.Warnings) != 1 || r.Warnings[0].Open || r.Warnings[0].Down != 570 ||
		*r.Warnings[0].Pixel != (pixelJSON{Elapsed: 600, Awake: 600, OffWifi: 570}) {
		t.Fatalf("readout after recovery %+v", r)
	}
	if r.Seconds[HealthStale] != 570 || r.Seconds[HealthReady] != 30+60+600 || !r.Clock || len(r.Hours) != 1 ||
		*r.Pixel != (pixelJSON{Elapsed: 1250, Awake: 1250, OffWifi: 570}) || !r.Hours[0].Start.Equal(start.Truncate(time.Second)) {
		t.Fatalf("baseline %+v %+v", r.Seconds, r.Pixel)
	}
}

// A Pixel that keeps dozing off is one trouble, not many dips: it is
// announced once, whatever its reason does meanwhile, and its clock says
// how long it slept. A single short dip is counted, not announced.
func TestWatchCountsDipsAndWarnsOnceForAPixelThatKeepsDozing(t *testing.T) {
	w := newWatched(t)
	pixel := c.Clock{ElapsedMs: 60_000, AwakeMs: 60_000}
	w.send(advance(&pixel, 0, 0, 0), nil)
	w.step(0)
	start := w.clock
	// One 40 s doze, then a minute and more of reports.
	w.steps(50 * time.Second)
	w.send(advance(&pixel, 10*time.Second, 40*time.Second, 0), nil)
	for range 8 {
		w.step(10 * time.Second)
		w.send(advance(&pixel, 10*time.Second, 0, 0), nil)
	}
	w.expect("INFO stale dip=30s")
	r := w.read()
	if r.Dips != 1 || r.Alerts != 0 || len(r.Warnings) != 0 || r.Seconds[HealthStale] != 30 || len(r.RecentDips) != 1 {
		t.Fatalf("one dip %+v", r)
	}
	// It began when the report expired, 30 s after the last one, and
	// lasted until the next report: 30 s.
	if d := r.RecentDips[0]; d.Reason != HealthStale || d.Down != 30 || !d.Since.Equal(start.Add(30*time.Second).Truncate(time.Second).UTC()) {
		t.Fatalf("dip %+v, start %v", d, start)
	}
	// Then it sleeps 50 s of every minute: calls through it fail most of
	// the time, though it reports between naps.
	for cycle := range 10 {
		w.steps(60 * time.Second)
		w.send(advance(&pixel, 10*time.Second, 50*time.Second, 0), nil)
		if w.step(0) != HealthReady {
			t.Fatal("not ready between naps")
		}
		if cycle == 0 {
			w.expect("INFO stale dip=30s")
		}
	}
	w.expect("INFO stale dip=30s", "WARN stale bad_for=1m0s")
	// Its reason changes, still one warning.
	for _, edit := range []func(*c.Report){
		func(r *c.Report) { r.Network = c.Unavailable },
		func(r *c.Report) { r.IncomingSIP = c.Unavailable },
		func(r *c.Report) { r.Audio = c.Unknown },
	} {
		w.step(10 * time.Second)
		w.send(advance(&pixel, 10*time.Second, 0, 0), edit)
		w.step(0)
	}
	w.expect("INFO stale dip=30s", "WARN stale bad_for=1m0s")
	// It stays awake: a minute of reports ends it.
	for range 8 {
		w.step(10 * time.Second)
		w.send(advance(&pixel, 10*time.Second, 0, 0), nil)
	}
	w.expect("INFO stale dip=30s", "WARN stale bad_for=1m0s", "INFO stale down_for=10m20s pixel_asleep=8m20s pixel_off_wifi=0s")
	r = w.read()
	if r.Alerts != 1 || r.Dips != 1 || len(r.RecentDips) != 1 || len(r.Warnings) != 1 || r.Warnings[0].Pixel.Asleep != 500 || r.Pixel.Asleep != 540 {
		t.Fatalf("after dozing %+v", r)
	}
	// A new trouble after recovery is a new warning.
	w.source.peer = ""
	for range 8 {
		w.step(10 * time.Second)
		w.send(advance(&pixel, 10*time.Second, 0, 0), nil)
	}
	w.expect("INFO stale dip=30s", "WARN stale bad_for=1m0s", "INFO stale down_for=10m20s pixel_asleep=8m20s pixel_off_wifi=0s",
		"WARN sip bad_for=1m0s")
	if r := w.read(); r.Alerts != 2 || len(r.Warnings) != 2 || !r.Warnings[1].Open || r.Warnings[1].Reason != HealthSIP ||
		*r.Warnings[1].Pixel != (pixelJSON{Elapsed: 70, Awake: 70}) {
		t.Fatalf("second warning %+v", r)
	}
}

// What the Pixel didn't say stays unknown: signals it couldn't check, an
// older Gateway without a clock, and a Pixel that restarted mid-outage.
func TestWatchKeepsUnknownDataUnknown(t *testing.T) {
	w := newWatched(t)
	// Gateway 0.12.0 and older: no clock in any report.
	w.send(nil, nil)
	w.step(0)
	w.steps(100 * time.Second)
	w.send(nil, func(r *c.Report) { r.Network = c.Unknown })
	w.step(0)
	for range 8 {
		w.step(10 * time.Second)
		w.send(nil, nil)
	}
	w.expect("WARN stale bad_for=1m0s", "INFO stale down_for=1m30s pixel_asleep=unknown pixel_off_wifi=unknown")
	r := w.read()
	if r.Clock || r.Pixel != nil || r.Hours[0].Pixel != nil || r.Warnings[0].Pixel != nil {
		t.Fatalf("invented the Pixel's time %+v", r)
	}
	// Signals the Pixel couldn't check are a warning of their own.
	for range 8 {
		w.step(10 * time.Second)
		w.send(nil, func(r *c.Report) { r.Selection = c.Unverified })
	}
	w.step(10 * time.Second)
	for range 7 {
		w.send(nil, nil)
		w.step(10 * time.Second)
	}
	w.expect("WARN stale bad_for=1m0s", "INFO stale down_for=1m30s pixel_asleep=unknown pixel_off_wifi=unknown",
		"WARN unknown bad_for=1m0s", "INFO unknown down_for=1m20s pixel_asleep=unknown pixel_off_wifi=unknown")
	// With a clock, but the Pixel restarted during the outage: its new
	// clock can't account for the time before.
	pixel := c.Clock{ElapsedMs: 7_200_000, AwakeMs: 7_000_000, OffWifiMs: 1000}
	w.send(advance(&pixel, 0, 0, 0), nil)
	w.steps(100 * time.Second)
	restarted := c.Clock{ElapsedMs: 5_000, AwakeMs: 5_000}
	w.send(&restarted, nil)
	w.step(0)
	for range 7 {
		w.step(10 * time.Second)
		w.send(advance(&restarted, 10*time.Second, 0, 0), nil)
	}
	w.expect("WARN stale bad_for=1m0s", "INFO stale down_for=1m30s pixel_asleep=unknown pixel_off_wifi=unknown",
		"WARN unknown bad_for=1m0s", "INFO unknown down_for=1m20s pixel_asleep=unknown pixel_off_wifi=unknown",
		"WARN stale bad_for=1m0s", "INFO stale down_for=1m10s pixel_asleep=unknown pixel_off_wifi=unknown")
	r = w.read()
	if !r.Clock || r.Pixel == nil || *r.Pixel != (pixelJSON{Elapsed: 70, Awake: 70}) {
		t.Fatalf("baseline across a Pixel restart %+v", r.Pixel)
	}
}

// Switching calls off or removing the Pixel ends a warning without an
// "again". The watch is memory only: a restart starts it afresh.
func TestWatchEndsQuietlyAndForgetsOnRestart(t *testing.T) {
	w := newWatched(t)
	w.step(0)
	w.steps(60 * time.Second)
	w.expect("WARN missing bad_for=1m0s")
	w.steps(30 * time.Second)
	w.admin("calls off")
	w.step(0)
	w.steps(10 * time.Minute)
	w.expect("WARN missing bad_for=1m0s", "INFO gateway calls no longer watched; their warning ends without recovery")
	r := w.read()
	if r.Health != HealthOff || r.Alerts != 1 || len(r.Warnings) != 1 || r.Warnings[0].Open || r.Warnings[0].Down != 90 ||
		r.Seconds[HealthOff] != 600 || r.Seconds[HealthMissing] != 90 {
		t.Fatalf("after calls off %+v", r)
	}
	// On again, still no report: a new warning.
	w.admin("calls on")
	w.step(0)
	w.steps(60 * time.Second)
	w.admin("revoke")
	w.step(0)
	w.expect("WARN missing bad_for=1m0s", "INFO gateway calls no longer watched; their warning ends without recovery",
		"WARN missing bad_for=1m0s", "INFO gateway calls no longer watched; their warning ends without recovery")
	w.restart()
	if r := w.read(); r.Alerts != 0 || len(r.Warnings) != 0 || len(r.Hours) != 0 || r.Health != HealthOff {
		t.Fatalf("restored the watch %+v", r)
	}
}

// The baseline keeps the last 48 hours, hour by hour on Link's clock, with
// each step's time split at the hours it crosses.
func TestWatchKeepsTheLastTwoDays(t *testing.T) {
	w := newWatched(t)
	start := w.clock
	w.admin("calls off")
	w.step(0)
	for range 2 * 50 {
		w.step(30 * time.Minute)
	}
	w.step(45 * time.Minute)
	r := w.read()
	if len(r.Hours) != WatchHours || !r.Hours[0].Start.Equal(start.Add(3*time.Hour).Truncate(time.Second)) {
		t.Fatalf("%d hours from %s", len(r.Hours), r.Hours[0].Start)
	}
	for i, h := range r.Hours {
		want := int64(3600)
		if i == len(r.Hours)-1 {
			want = 45 * 60
		}
		if h.Seconds[HealthOff] != want || len(h.Seconds) != 1 || !h.Start.Equal(start.Add(time.Duration(i+3)*time.Hour).Truncate(time.Second)) {
			t.Fatalf("hour %d %+v", i, h)
		}
	}
	if r.Seconds[HealthOff] != 47*3600+45*60 {
		t.Fatalf("total %+v", r.Seconds)
	}
}

// The readout keeps the last 20 dips, oldest first, and counts them all.
// Each one is also one log line with its reason and length, nothing more.
func TestWatchKeepsTheLastDips(t *testing.T) {
	w := newWatched(t)
	w.send(nil, nil)
	w.step(0)
	var starts []time.Time
	for range watchDips + 5 {
		// The last report, 10 s old, expires 20 s on; the next comes 20 s
		// later, and the step after it sees calls ready again.
		w.steps(30 * time.Second)
		starts = append(starts, w.clock.Add(-10*time.Second).Truncate(time.Second).UTC())
		w.steps(10 * time.Second)
		for range 7 {
			w.send(nil, nil)
			w.step(10 * time.Second)
		}
	}
	r := w.read()
	if r.Dips != watchDips+5 || r.Alerts != 0 || len(r.RecentDips) != watchDips {
		t.Fatalf("dips %d alerts %d kept %d", r.Dips, r.Alerts, len(r.RecentDips))
	}
	for i, d := range r.RecentDips {
		if d.Reason != HealthStale || d.Down != 30 || !d.Since.Equal(starts[i+5]) {
			t.Fatalf("dip %d: %+v, want since %v", i, d, starts[i+5])
		}
	}
	events := w.events()
	if len(events) != watchDips+5 || events[len(events)-1] != "INFO stale dip=30s" {
		t.Fatalf("events %v", events)
	}
	for _, line := range strings.Split(strings.TrimSpace(w.out.String()), "\n") {
		var e map[string]any
		if json.Unmarshal([]byte(line), &e) != nil || len(e) != 5 || e["msg"] != "gateway calls dip" {
			t.Fatalf("dip line %s", line)
		}
	}
}
