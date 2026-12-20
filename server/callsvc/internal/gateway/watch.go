package gateway

import (
	"encoding/json"
	"log/slog"
	"slices"
	"time"

	c "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
)

// The owner's watch on calls through the Pixel (gateway/WATCH.md). It
// reads the same live report and contact probe as a new call and names why
// calls can't go through the Pixel, so Link warns once in its log when the
// Pixel looks paired but can't take calls, and once when it can again. The
// owner reads it with `link-callsvc gateway watch` (as root on Link). Memory
// only, never saved, and never evidence: it can't open or close a route.

// Health is the calls route through the Pixel as the watch sees it now.
// Fixed words only.
type Health string

const (
	// HealthOff: not watched. No pairing, calls switched off, or calls
	// don't go through the Pixel on this Link.
	HealthOff Health = "off"
	// HealthReady: a new call would go through the Pixel now.
	HealthReady Health = "ready"
	// HealthLink: Link's own side failed: Asterisk lacks the Pixel's SIP
	// account, or the Gateway listener stopped.
	HealthLink Health = "link"
	// HealthMissing: no report since Link started or the pairing began.
	HealthMissing Health = "missing"
	// HealthStale: reports stopped. The last one expired, silently or after
	// a failed exchange. The Pixel's next clock says whether it was asleep
	// or off home Wi-Fi meanwhile.
	HealthStale Health = "stale"
	// HealthCellular: the Pixel reports no SIM, a different SIM or no
	// mobile service.
	HealthCellular Health = "cellular"
	// HealthSIP: the Pixel isn't signed in to Asterisk for calls, by its own
	// report or by Link's contact check.
	HealthSIP Health = "sip"
	// HealthPixel: something on the Pixel needs the owner: a permission,
	// the first unlock or call audio.
	HealthPixel Health = "pixel"
	// HealthUnknown: the Pixel reports it couldn't tell.
	HealthUnknown Health = "unknown"
)

// The watch warns after WatchDownAfter of continuous trouble and says calls
// work again after WatchRestoredAfter of continuous health. Shorter dips are
// counted and logged, not announced, and the last watchDips are kept with
// their start, length and reason.
const (
	WatchDownAfter     = time.Minute
	WatchRestoredAfter = time.Minute
	// WatchHours is how much the watch keeps, in whole hours: the baseline.
	WatchHours = 48
	// watchEpisodes is how many recent warnings the readout lists.
	watchEpisodes = 20
	// watchDips is how many recent dips the readout lists.
	watchDips = 20
	// watchTicks is how often, in seconds, the listener's ticker steps the
	// watch, about once per Pixel poll.
	watchTicks = 10
)

// pixelTime is how the Pixel's own clock advanced over a stretch of Link's
// time, from consecutive reports of one Pixel run.
type pixelTime struct {
	elapsed, awake, offWifi time.Duration
}

func (p *pixelTime) add(o pixelTime) {
	p.elapsed += o.elapsed
	p.awake += o.awake
	p.offWifi += o.offWifi
}

// hour is one hour of the baseline, by Link's elapsed clock.
type hour struct {
	start  time.Time // Link's wall clock when it began
	index  time.Duration
	spent  map[Health]time.Duration
	alerts int        // warnings
	dips   int        // trouble that ended before it was announced
	pixel  *pixelTime // nil: no report in this hour carried the Pixel's clock
}

// episode is one warning, from the start of its trouble to recovery.
type episode struct {
	reason    Health
	start     time.Duration
	at        time.Time
	recovered time.Duration // 0 while open
	pixel     *pixelTime    // the Pixel's account of it; nil: unknown
}

// dip is one stretch of trouble that ended before it was announced.
type dip struct {
	reason Health        // what the trouble began with
	at     time.Time     // Link's wall clock when it began
	length time.Duration // from its start until calls were ready again
}

type watch struct {
	started   bool
	origin    time.Duration // Link's elapsed time at the first step
	originAt  time.Time     // Link's wall clock then
	last      time.Duration // the previous step
	health    Health
	since     time.Duration // when health began
	bad       bool          // in trouble: from the first step not ready until a minute of ready ones
	badSince  time.Duration // when the trouble began
	badReason Health        // what it began with
	goodSince time.Duration // when the current ready steps began, within trouble
	pending   *pixelTime    // the Pixel's account of the current trouble; nil: unknown
	alert     *episode      // announced, not yet recovered
	episodes  []*episode    // newest last
	dips      []dip         // the last watchDips, newest last
	hours     []*hour       // oldest first
	clock     *c.Clock      // the last report's clock; nil: none or unknown
	log       *slog.Logger
}

func (w *watch) logger() *slog.Logger {
	if w.log != nil {
		return w.log
	}
	return slog.Default()
}

// health classifies the calls route with s.mu held. It reads the last
// accepted report and the contact check Link made with it (and at each line
// check), never probing Asterisk itself and never changing what a new call
// sees: a report past its deadline counts as gone, as it does for a call.
func (s *Slot) health() Health {
	if s.voice == nil || s.pair == (record{}) || s.legacy() || !s.pair.Enabled.Calls {
		return HealthOff
	}
	if s.failed || !s.voice.provisioned {
		return HealthLink
	}
	r := s.live.report
	if age := s.elapsed() - s.live.issued; r == nil || age < 0 || age >= c.ReportTTL {
		if s.seen.at.IsZero() {
			return HealthMissing
		}
		return HealthStale // Expired silently, or the last exchange failed.
	}
	switch {
	case !s.live.challenge.Enabled.Calls:
		// It answered a challenge from before Link could send calls through
		// the Pixel, as when a failed Asterisk reload was retried since.
		return HealthStale
	case r.Selection == c.Missing || r.Selection == c.Changed || r.Network == c.Unavailable:
		return HealthCellular
	case r.Selection != c.Matched || r.Network == c.Unknown:
		return HealthUnknown
	case r.Network != c.Ready:
		return HealthPixel // A permission, or the first unlock.
	}
	switch r.IncomingSIP {
	case c.Ready:
	case c.Unavailable:
		return HealthSIP
	case c.Unknown:
		return HealthUnknown
	default:
		return HealthPixel
	}
	switch r.Audio {
	case c.Ready:
	case c.Unknown:
		return HealthUnknown
	default:
		return HealthPixel
	}
	if s.live.voiceLost || s.contact == nil {
		// The Pixel reports it is ready, but Link found no SIP contact from
		// it, or a changed one, since that report.
		return HealthSIP
	}
	return HealthReady
}

// watchStep moves the watch to now with s.mu held: the listener's ticker
// calls it, and so does every readout. It accrues the time since the last
// step to the state seen then, so calling it more often changes nothing.
//
// Trouble starts at the first step that isn't ready and ends only after
// WatchRestoredAfter of ready steps, so a Pixel that keeps dropping out
// for most of each minute is one trouble, not many dips. It is announced
// once, when it has lasted WatchDownAfter, and once when it ends.
func (s *Slot) watchStep() {
	w := &s.watch
	now := s.elapsed()
	h := s.health()
	if !w.started {
		w.started, w.origin, w.originAt, w.last, w.health, w.since = true, now, s.now(), now, h, now
	}
	// Split the time since the last step at the hours it crosses.
	for from := w.last; from < now; {
		b := w.hour(from)
		to := min(now, w.origin+(b.index+1)*time.Hour)
		b.spent[w.health] += to - from
		from = to
	}
	if now > w.last {
		w.last = now
	}
	previous := w.health
	if h != w.health {
		w.health, w.since = h, now
	}
	if w.alert != nil {
		w.alert.pixel = w.pending
	}
	switch h {
	case HealthOff:
		if w.alert != nil {
			// Never "works again": calls were switched off or the pairing
			// ended, so calls don't go through the Pixel at all.
			w.logger().Info("gateway calls no longer watched; their warning ends without recovery")
			w.alert.recovered = now
			w.alert = nil
		}
		w.bad, w.pending = false, nil
	case HealthReady:
		if !w.bad {
			break
		}
		if previous != HealthReady {
			w.goodSince = now
		}
		if now-w.goodSince < WatchRestoredAfter {
			break
		}
		w.bad = false
		e := w.alert
		if e == nil {
			w.hour(now).dips++
			w.pending = nil
			d := dip{reason: w.badReason, at: s.now().Add(w.badSince - now).Truncate(time.Second).UTC(), length: w.goodSince - w.badSince}
			w.dips = append(w.dips, d)
			if len(w.dips) > watchDips {
				w.dips = w.dips[len(w.dips)-watchDips:]
			}
			w.logger().Info("gateway calls dip", "gateway_calls", string(d.reason), "seconds", int64(d.length/time.Second))
			break
		}
		e.recovered, w.alert, w.pending = w.goodSince, nil, nil
		asleep, offWifi := any("unknown"), any("unknown")
		if p := e.pixel; p != nil {
			asleep, offWifi = (p.elapsed - p.awake).Truncate(time.Second), p.offWifi.Truncate(time.Second)
		}
		w.logger().Info("gateway calls go through the Pixel again", "gateway_calls", string(e.reason),
			"down_for", (e.recovered - e.start).Truncate(time.Second), "pixel_asleep", asleep, "pixel_off_wifi", offWifi)
	default:
		if !w.bad {
			// The next clocks cover this trouble from the last report's
			// clock on; without one it stays unknown.
			w.bad, w.badSince, w.badReason, w.pending = true, now, h, nil
			if w.clock != nil {
				w.pending = &pixelTime{}
			}
		}
		if w.alert == nil && now-w.badSince >= WatchDownAfter {
			e := &episode{reason: h, start: w.badSince, at: s.now().Add(w.badSince - now).Truncate(time.Second).UTC(), pixel: w.pending}
			w.alert = e
			w.episodes = append(w.episodes, e)
			if len(w.episodes) > watchEpisodes {
				w.episodes = w.episodes[1:]
			}
			w.hour(now).alerts++
			w.logger().Warn("gateway calls can't go through the Pixel though it is paired", "gateway_calls", string(h),
				"bad_for", (now - w.badSince).Truncate(time.Second))
		}
	}
}

// hour returns the baseline hour holding at, an elapsed time since the
// first step, making it when due. It keeps the last WatchHours, in order.
func (w *watch) hour(at time.Duration) *hour {
	index := max(at-w.origin, 0) / time.Hour
	i := len(w.hours)
	for i > 0 && w.hours[i-1].index >= index {
		if w.hours[i-1].index == index {
			return w.hours[i-1]
		}
		i--
	}
	h := &hour{index: index, start: w.originAt.Add(index * time.Hour).Truncate(time.Second).UTC(), spent: map[Health]time.Duration{}}
	w.hours = slices.Insert(w.hours, i, h)
	if len(w.hours) > WatchHours {
		w.hours = w.hours[len(w.hours)-WatchHours:]
	}
	return h
}

// watchClock takes an accepted report's clock with s.mu held. Consecutive
// clocks of one Pixel run give its elapsed, awake and off-Wi-Fi time in
// between; a smaller elapsed time is a new run. A report without a clock
// (an older Gateway) or a new run leaves that stretch unknown.
func (s *Slot) watchClock(clock *c.Clock) {
	w := &s.watch
	if !w.started {
		s.watchStep()
	}
	previous := w.clock
	w.clock = clock
	if clock == nil || previous == nil || clock.ElapsedMs < previous.ElapsedMs {
		if w.bad {
			w.pending = nil // Part of the trouble is unaccounted for.
		}
		return
	}
	ms := func(now, then int64, limit time.Duration) time.Duration {
		return min(max(time.Duration(now-then)*time.Millisecond, 0), limit)
	}
	elapsed := ms(clock.ElapsedMs, previous.ElapsedMs, time.Duration(c.MaxClock)*time.Millisecond)
	span := pixelTime{elapsed: elapsed, awake: ms(clock.AwakeMs, previous.AwakeMs, elapsed),
		offWifi: ms(clock.OffWifiMs, previous.OffWifiMs, elapsed)}
	h := w.hour(s.elapsed())
	if h.pixel == nil {
		h.pixel = &pixelTime{}
	}
	h.pixel.add(span)
	// A report that ends a stretch of trouble arrives before the next step
	// sees it end, so its clock covers that stretch. Reports while the
	// steps see calls ready again add nothing to the trouble.
	if w.bad && w.pending != nil && w.health != HealthReady {
		w.pending.add(span)
	}
}

// watchReadout is `gateway watch`: the state now, the open warning, the
// last warnings and the baseline, as fixed words, times and durations.
func (s *Slot) watchReadout() (string, error) {
	s.watchStep()
	w := &s.watch
	now := s.elapsed()
	seconds := func(d time.Duration) int64 { return int64(d / time.Second) }
	type pixelOut struct {
		Elapsed int64 `json:"elapsed_s"`
		Awake   int64 `json:"awake_s"`
		Asleep  int64 `json:"asleep_s"`
		OffWifi int64 `json:"off_wifi_s"`
	}
	pixel := func(p *pixelTime) *pixelOut {
		if p == nil {
			return nil
		}
		return &pixelOut{seconds(p.elapsed), seconds(p.awake), seconds(p.elapsed - p.awake), seconds(p.offWifi)}
	}
	spent := func(m map[Health]time.Duration) map[Health]int64 {
		out := map[Health]int64{}
		for h, d := range m {
			if d > 0 {
				out[h] = seconds(d)
			}
		}
		return out
	}
	type hourOut struct {
		Start   time.Time        `json:"start"`
		Seconds map[Health]int64 `json:"seconds"`
		Alerts  int              `json:"alerts"`
		Dips    int              `json:"dips"`
		Pixel   *pixelOut        `json:"pixel"`
	}
	type dipOut struct {
		Reason Health    `json:"reason"`
		Since  time.Time `json:"since"`
		Down   int64     `json:"down_s"`
	}
	type episodeOut struct {
		Reason Health    `json:"reason"`
		Since  time.Time `json:"since"`
		Down   int64     `json:"down_s"`
		Open   bool      `json:"open"`
		Pixel  *pixelOut `json:"pixel"`
	}
	out := struct {
		Health     Health           `json:"health"`
		For        int64            `json:"for_s"`
		Clock      bool             `json:"pixel_clock"`
		Seconds    map[Health]int64 `json:"seconds"`
		Alerts     int              `json:"alerts"`
		Dips       int              `json:"dips"`
		Pixel      *pixelOut        `json:"pixel"`
		Episodes   []episodeOut     `json:"warnings"`
		RecentDips []dipOut         `json:"recent_dips"`
		Hours      []hourOut        `json:"hours"`
	}{Health: w.health, For: seconds(now - w.since), Clock: w.clock != nil, Episodes: []episodeOut{}, RecentDips: []dipOut{}, Hours: []hourOut{}}
	total := map[Health]time.Duration{}
	var pixelTotal *pixelTime
	for _, h := range w.hours {
		for k, d := range h.spent {
			total[k] += d
		}
		out.Alerts += h.alerts
		out.Dips += h.dips
		if h.pixel != nil {
			if pixelTotal == nil {
				pixelTotal = &pixelTime{}
			}
			pixelTotal.add(*h.pixel)
		}
		out.Hours = append(out.Hours, hourOut{h.start, spent(h.spent), h.alerts, h.dips, pixel(h.pixel)})
	}
	out.Seconds, out.Pixel = spent(total), pixel(pixelTotal)
	for _, e := range w.episodes {
		end := e.recovered
		if e == w.alert {
			end = now
		}
		out.Episodes = append(out.Episodes, episodeOut{e.reason, e.at, seconds(end - e.start), e == w.alert, pixel(e.pixel)})
	}
	for _, d := range w.dips {
		out.RecentDips = append(out.RecentDips, dipOut{d.reason, d.at, seconds(d.length)})
	}
	raw, err := json.Marshal(out)
	return string(raw), err
}
