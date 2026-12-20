package engine

import (
	"context"
	"encoding/csv"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/ari"
	"github.com/DigitalPals/link/server/callsvc/internal/gateway"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

type mobileFixture struct {
	stale, revoked, changed atomic.Bool
}

func (m *mobileFixture) VoiceHealthy() bool { return !m.stale.Load() && !m.revoked.Load() }
func (m *mobileFixture) Account() string    { return "pixel-" + strings.Repeat("a", 32) }
func (m *mobileFixture) Admit() (gateway.Line, bool) {
	line := gateway.Line{Account: m.Account(), Local: "192.168.10.2:5061", Peer: "192.168.10.5:32000", Contact: "one"}
	if m.changed.Load() {
		line.Contact = "two"
	}
	return line, !m.stale.Load() && !m.revoked.Load()
}
func (m *mobileFixture) Alive(line gateway.Line) bool {
	return line.Account == m.Account() && !m.revoked.Load()
}
func (m *mobileFixture) TrunkRegistered(context.Context) (bool, error) { return !m.stale.Load(), nil }
func (m *mobileFixture) offer(id, caller string) ari.Event {
	l, _ := m.Admit()
	return ari.Event{Type: "StasisStart", Args: []string{"pixel"}, Channel: &ari.Channel{ID: id, Name: "PJSIP/" + l.Account + "-00000001",
		Dialplan: ari.DialplanCEP{Context: "from-link-gateway", Exten: "link-incoming"}, Caller: ari.CallerID{Number: "+31612345678"},
		ChannelVars: map[string]string{"LINK_PEER": l.Peer, "LINK_LOCAL": l.Local, "LINK_CALLER": caller, "LINK_CALLER_COUNT": "1"}}}
}

func mobileHarness(t *testing.T) (*testHarness, *mobileFixture, contract.DeviceID) {
	m := &mobileFixture{}
	h := newTestHarness(t, func(cfg *Config) {
		cfg.Mobile = m
		cfg.RingTimeout = time.Minute
		cfg.JoinTimeout = time.Minute
		cfg.OutboundJoinTimeout = time.Minute
		cfg.OutboundDialTimeout = time.Minute
	})
	return h, m, h.enrollDevice("one", contract.PlatformAndroid).Device.DeviceID
}

func TestPixelCallFlows(t *testing.T) {
	file, err := os.Open("../../../../gateway/contract/fixtures/voice-flows.csv")
	if err != nil {
		t.Fatal(err)
	}
	defer file.Close()
	rows, err := csv.NewReader(file).ReadAll()
	if err != nil {
		t.Fatal(err)
	}
	for _, row := range rows[1:] {
		t.Run(row[0], func(t *testing.T) {
			h, m, d := mobileHarness(t)
			ctx := context.Background()
			e := h.eng
			var id contract.CallID
			var states []string
			observe := func() {
				view, err := e.GetCall(d, id)
				if err != nil || view.Validate() != nil {
					t.Fatal("invalid Link view")
				}
				states = append(states, string(view.State))
			}
			gone := func(channel string, cause int) {
				e.HandleARIEvent(ctx, ari.Event{Type: "ChannelDestroyed", Channel: &ari.Channel{ID: channel}, Cause: cause})
			}
			end := func() {
				if _, err := e.HangupCall(ctx, d, id); err != nil {
					t.Fatal(err)
				}
			}
			if row[1] == "inbound" {
				offer := m.offer("in", "restricted")
				e.HandleARIEvent(ctx, offer)
				e.HandleARIEvent(ctx, offer)
				views := e.ActiveCallsFor(d)
				if len(views) != 1 || views[0].Remote.Number != "" || views[0].Remote.Presentation != contract.PresentationRestricted {
					t.Fatal("caller privacy")
				}
				id = views[0].CallID
				observe()
				switch row[0] {
				case "occupied":
					m.stale.Store(true)
					e.HandleARIEvent(ctx, m.offer("second", "unavailable"))
					if cause, _ := h.ari.hangupCause("second"); cause != 17 {
						t.Fatal("second offer did not get busy")
					}
					if _, err := e.PlaceCall(ctx, d, string(contract.NewCallID()), contract.PlaceCallRequest{To: "1233"}); err == nil || err.Code != contract.ErrLineBusy {
						t.Fatal("lost busy")
					}
				case "caller_cancels":
					gone("in", 16)
				case "no_answer":
					e.onRingTimeout(id)
				case "all_decline":
					if _, err := e.DeclineCall(ctx, d, id); err != nil {
						t.Fatal(err)
					}
				default:
					answer, err := e.AnswerCall(ctx, d, id)
					if err != nil || answer.Join == nil || len(h.ari.answered) != 0 {
						t.Fatal("early answer")
					}
					observe()
					switch row[0] {
					case "cancel_during_join":
						gone("in", 16)
					case "winner_cancels":
						end()
					case "join_fails":
						m.changed.Store(true)
						h.simulateJoin("dev", d, answer.Join.Extension)
						if len(h.ari.answered) != 0 {
							t.Fatal("answered replaced contact")
						}
					default:
						h.simulateJoin("dev", d, answer.Join.Extension)
						observe()
						if row[0] == "winner_hangs_up" {
							end()
						} else {
							gone("in", 16)
						}
					}
				}
			} else {
				req := contract.PlaceCallRequest{To: "0612345678"}
				key := string(contract.NewCallID())
				placed, err := e.PlaceCall(ctx, d, key, req)
				if err != nil || len(h.ari.originated) != 0 {
					t.Fatal("premature originate")
				}
				id = placed.Call.CallID
				observe()
				if retry, err := e.PlaceCall(ctx, d, key, req); err != nil || retry.Call.CallID != id {
					t.Fatal("idempotency")
				}
				if row[0] == "cancel_before_join" {
					end()
				} else {
					if row[0] == "lost_registration_before_dial" {
						m.stale.Store(true)
					}
					h.simulateJoin("dev", d, placed.Join.Extension)
					if m.stale.Load() {
						if len(h.ari.originated) != 0 {
							t.Fatal("dialed on stale registration")
						}
					} else {
						observe()
						h.simulateJoin("dev", d, placed.Join.Extension)
						if len(h.ari.originated) != 1 {
							t.Fatal("originate count")
						}
						p := h.ari.originated[0]
						if p.CallerID != "" || p.Endpoint != "PJSIP/+31612345678@"+m.Account() || strings.Join(p.Formats, ",") != "opus,ulaw,alaw" {
							t.Fatal("wrong originate policy")
						}
						switch row[0] {
						case "cancel_before_answer":
							end()
						case "mobile_busy":
							gone(p.ChannelID, 17)
						default:
							if row[0] == "preflight_lost_before_answer" {
								m.stale.Store(true)
							}
							event := ari.Event{Type: "StasisStart", Args: []string{"outbound", string(id)}, Channel: &ari.Channel{ID: p.ChannelID, Name: "PJSIP/" + m.Account() + "-00000002"}}
							e.HandleARIEvent(ctx, event)
							if !m.stale.Load() {
								observe()
								if row[0] == "client_hangs_up" {
									end()
								} else {
									gone(p.ChannelID, 16)
								}
							}
						}
					}
				}
			}
			history := e.ListHistory(d, contract.HistoryQuery{Limit: 10})
			if strings.Join(states, " ") != row[2] || len(history.Entries) != 1 {
				t.Fatalf("states %v, history %d", states, len(history.Entries))
			}
			entry := history.Entries[0]
			if entry.Validate() != nil || string(entry.EndReason) != row[3] || string(entry.Outcome) != row[4] {
				t.Fatalf("end %s history %s", entry.EndReason, entry.Outcome)
			}
			if row[0] != "occupied" && (len(e.ActiveCallsFor(d)) != 0 || len(h.ari.bridges) != 0) {
				t.Fatal("teardown")
			}
		})
	}
}

func TestPixelAdmissionAndFirstAnswer(t *testing.T) {
	h, m, android := mobileHarness(t)
	ios := h.enrollDevice("two", contract.PlatformIOS).Device.DeviceID
	ctx := context.Background()
	e := h.eng
	e.HandleARIEvent(ctx, ari.Event{
		Type:        "StasisStart",
		Application: contract.StasisApp,
		Channel: &ari.Channel{
			ID:       "other",
			Name:     "PJSIP/untrusted-0001",
			Caller:   ari.CallerID{Number: "+31612345678"},
			Dialplan: ari.DialplanCEP{Context: "link-inbound-call", Exten: "s"},
		},
	})
	for _, key := range []string{"LINK_PEER", "LINK_LOCAL", "LINK_CALLER_COUNT", "account", "context", "target"} {
		ev := m.offer(key, "+31612345678")
		switch key {
		case "account":
			ev.Channel.Name = "PJSIP/other-00000001"
		case "context":
			ev.Channel.Dialplan.Context = "from-mobile"
		case "target":
			ev.Channel.Dialplan.Exten = "1233"
		default:
			ev.Channel.ChannelVars[key] = "2"
		}
		e.HandleARIEvent(ctx, ev)
	}
	if len(h.ari.ringed) != 0 {
		t.Fatal("untrusted ingress")
	}
	e.HandleARIEvent(ctx, m.offer("in", "+31612345678"))
	view := e.ActiveCallsFor(ios)[0]
	if view.Remote.Number != "+31612345678" {
		t.Fatal("missing caller")
	}
	type result struct {
		device contract.DeviceID
		resp   contract.AnswerResponse
		err    *APIError
	}
	answers := make(chan result, 2)
	for _, d := range []contract.DeviceID{ios, android} {
		go func() { resp, err := e.AnswerCall(ctx, d, view.CallID); answers <- result{d, resp, err} }()
	}
	a, b := <-answers, <-answers
	if a.err != nil {
		a, b = b, a
	}
	if a.err != nil || a.resp.Join == nil || b.err == nil || b.err.Code != contract.ErrAnsweredElsewhere {
		t.Fatal("first answer")
	}
	h.simulateJoin("wrong", b.device, a.resp.Join.Extension)
	if len(h.ari.answered) != 0 {
		t.Fatal("losing join answered")
	}
	h.simulateJoin("winner", a.device, a.resp.Join.Extension)
	h.simulateJoin("again", a.device, a.resp.Join.Extension)
	if len(h.ari.answered) != 2 || h.ari.answered[1] != "in" {
		t.Fatal("winner join")
	}
	m.revoked.Store(true)
	e.checkMobile(ctx)
	if len(e.ActiveCallsFor(a.device)) != 0 || len(h.ari.bridges) != 0 {
		t.Fatal("revocation retained call")
	}
	e.HandleARIEvent(ctx, m.offer("in", "unavailable"))
	if len(h.ari.ringed) != 1 {
		t.Fatal("late callback")
	}
	m.stale.Store(true)
	e.checkLine(ctx)
	health := e.AdminHealth()
	if health.TrunkRegistered || !health.ARIConnected {
		t.Fatal("stale registration")
	}
	if _, err := e.PlaceCall(ctx, android, string(contract.NewCallID()), contract.PlaceCallRequest{To: "1233"}); err == nil || err.Code != contract.ErrServiceUnavailable {
		t.Fatal("stale idle line")
	}
}

func restartPixel(t *testing.T, h *testHarness, client ari.Client) *Engine {
	t.Helper()
	h.eng.Flush()
	_, st, err := store.Open(filepath.Join(h.dir, "state"))
	if err != nil {
		t.Fatal(err)
	}
	e := New(h.eng.cfg, nil, st, client, nil, nil)
	t.Cleanup(e.Close)
	return e
}

// Asterisk accepts the dial but the response is lost. A cancellation may
// have reached Asterisk before there was a channel to hang up.
type lostOriginate struct {
	*fakeARI
	beforeCreate      func()
	hangupUnavailable atomic.Bool
}

func (a *lostOriginate) OriginateChannel(ctx context.Context, p ari.OriginateParams) (*ari.Channel, error) {
	if a.beforeCreate != nil {
		a.beforeCreate()
	}
	_, _ = a.fakeARI.OriginateChannel(ctx, p)
	return nil, context.DeadlineExceeded
}

func (a *lostOriginate) HangupChannel(ctx context.Context, id string, cause int) error {
	if strings.HasPrefix(id, "out-") && a.hangupUnavailable.Load() {
		return context.DeadlineExceeded
	}
	return a.fakeARI.HangupChannel(ctx, id, cause)
}

func TestPixelLostOriginateResponse(t *testing.T) {
	for _, scenario := range []string{"lost response", "cancel before create", "hangup unavailable"} {
		t.Run(scenario, func(t *testing.T) {
			h, m, d := mobileHarness(t)
			ctx := context.Background()
			req := contract.PlaceCallRequest{To: "1233"}
			a := &lostOriginate{fakeARI: h.ari}
			h.eng = restartPixel(t, h, a)
			h.eng.OnARIConnect(ctx)
			place := func() (contract.PlaceCallResponse, *APIError) {
				return h.eng.PlaceCall(ctx, d, string(contract.NewCallID()), req)
			}
			placed, err := place()
			if err != nil {
				t.Fatal(err)
			}
			want := contract.EndSetupFailed
			switch scenario {
			case "cancel before create":
				want = contract.EndCancelled
				a.beforeCreate = func() {
					if _, err := h.eng.HangupCall(ctx, d, placed.Call.CallID); err != nil {
						t.Fatal(err)
					}
					if _, err := place(); err == nil || err.Code != contract.ErrLineBusy {
						t.Fatal("released line while dial was in flight")
					}
				}
			case "hangup unavailable":
				a.hangupUnavailable.Store(true)
			}
			h.simulateJoin("dev", d, placed.Join.Extension)
			history := h.eng.ListHistory(d, contract.HistoryQuery{Limit: 10})
			if len(history.Entries) != 1 || history.Entries[0].EndReason != want {
				t.Fatal("incorrect terminal call history")
			}
			if a.hangupUnavailable.Load() {
				if _, err := place(); err == nil || err.Code != contract.ErrLineBusy {
					t.Fatal("released line before mobile cancellation succeeded")
				}
				h.eng.HandleARIEvent(ctx, m.offer("next", "restricted"))
				if cause, _ := a.hangupCause("next"); cause != 17 {
					t.Fatal("admitted incoming call during cancellation")
				}
				a.hangupUnavailable.Store(false)
				h.eng.checkMobile(ctx)
			}
			if live, _ := a.ListChannels(ctx); len(live) != 0 || len(a.originated) != 1 {
				t.Fatal("left a dial running or redialed after losing the response")
			}
			if _, err := place(); err != nil {
				t.Fatal("line still reserved after cancellation", err)
			}
		})
	}
}

func TestPixelRestartRecoversSavedCall(t *testing.T) {
	for _, phase := range []string{"ringing", "dialing", "connected"} {
		t.Run(phase, func(t *testing.T) {
			h, m, d := mobileHarness(t)
			ctx := context.Background()
			req := contract.PlaceCallRequest{To: "1233"}
			offer := m.offer("in", "restricted")
			if phase == "ringing" {
				h.ari.channels["in"] = *offer.Channel
				h.eng.HandleARIEvent(ctx, offer)
			} else {
				placed, err := h.eng.PlaceCall(ctx, d, string(contract.NewCallID()), req)
				if err != nil {
					t.Fatal(err)
				}
				id := placed.Call.CallID
				h.simulateJoin("dev", d, placed.Join.Extension)
				if phase == "connected" {
					h.eng.HandleARIEvent(ctx, ari.Event{Type: "StasisStart", Args: []string{"outbound", string(id)},
						Channel: &ari.Channel{ID: "out-" + string(id), Name: "PJSIP/" + m.Account() + "-00000001"}})
				}
			}
			dials := len(h.ari.originated)
			e := restartPixel(t, h, h.ari)
			if calls := e.ActiveCallsFor(d); len(calls) != 1 || string(calls[0].State) != phase {
				t.Fatal("missing saved call")
			}

			// A restored engine has no admission for the old call. The health
			// check can run before the first ARI connection.
			e.checkMobile(ctx)
			if len(e.ActiveCallsFor(d)) != 1 || len(h.ari.hangups) != 0 {
				t.Fatal("lost saved channel ownership before ARI recovery")
			}
			e.OnARIConnect(ctx)
			if phase == "ringing" {
				e.HandleARIEvent(ctx, offer) // Late delivery of the original offer.
			}
			e.OnARIConnect(ctx)
			history := e.ListHistory(d, contract.HistoryQuery{Limit: 10})
			if len(history.Entries) != 1 || history.Entries[0].EndReason != contract.EndServiceRestart {
				t.Fatal("missing or repeated restart history")
			}
			if len(h.ari.channels) != 0 || len(h.ari.bridges) != 0 || len(h.ari.originated) != dials {
				t.Fatal("restart retained or recreated a leg")
			}
			if _, err := e.PlaceCall(ctx, d, string(contract.NewCallID()), req); err != nil {
				t.Fatal("line still blocked after recovery", err)
			}
		})
	}
}

// slowListRecorder makes ListStoredRecordings wait while block is set,
// until release is closed.
type slowListRecorder struct {
	*fakeRecorder
	block   atomic.Bool
	entered chan struct{}
	release chan struct{}
}

func (r *slowListRecorder) ListStoredRecordings(ctx context.Context) ([]ari.StoredRecording, error) {
	if r.block.Load() {
		// A later sweep (the queued one after a connect) doesn't wait once
		// the test has released the list.
		select {
		case r.entered <- struct{}{}:
		case <-r.release:
		}
		<-r.release
	}
	return r.fakeRecorder.ListStoredRecordings(ctx)
}

// TestPixelReconnectSweepsAfterTheLineIsFree: on an ARI reconnect, the
// transcript sweep (slow stored-recording calls) runs in its own goroutine
// without holding the Pixel route, so it can't refuse Pixel calls with
// line_busy.
func TestPixelReconnectSweepsAfterTheLineIsFree(t *testing.T) {
	rec := &slowListRecorder{fakeRecorder: newFakeRecorder(t.TempDir()), entered: make(chan struct{}), release: make(chan struct{})}
	h := newTestHarness(t, func(cfg *Config) {
		cfg.Mobile = &mobileFixture{}
		cfg.Recorder = rec
		cfg.RecordingDir = rec.dir
	})
	rec.block.Store(true)
	defer close(rec.release)
	h.eng.OnARIConnect(context.Background())
	select {
	case <-rec.entered:
	case <-time.After(3 * time.Second):
		t.Fatal("no sweep on reconnect")
	}
	h.eng.mu.RLock()
	busy := h.eng.mobileWork
	h.eng.mu.RUnlock()
	if busy != 0 {
		t.Fatalf("the Pixel route was held (%d) while the sweep listed recordings", busy)
	}
}

// TestARIConnectDoesNotWaitForTheSweep: OnARIConnect returns (so the ARI
// client reads call events) while the transcript sweep's stored-recording
// list is stalled, with transcripts and the receptionist both off.
func TestARIConnectDoesNotWaitForTheSweep(t *testing.T) {
	rec := &slowListRecorder{fakeRecorder: newFakeRecorder(t.TempDir()), entered: make(chan struct{}), release: make(chan struct{})}
	h := newTestHarness(t, func(cfg *Config) {
		cfg.Recorder = rec
		cfg.RecordingDir = rec.dir
	})
	defer close(rec.release)
	rec.block.Store(true)
	done := make(chan struct{})
	go func() {
		h.eng.OnARIConnect(context.Background())
		close(done)
	}()
	select {
	case <-done:
	case <-time.After(3 * time.Second):
		t.Fatal("OnARIConnect waited for the transcript sweep")
	}
	select {
	case <-rec.entered:
	case <-time.After(3 * time.Second):
		t.Fatal("no sweep after ARI connected")
	}
}
