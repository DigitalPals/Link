package main

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"encoding/pem"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"math/big"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"syscall"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/ari"
	"github.com/DigitalPals/link/server/callsvc/internal/engine"
	"github.com/DigitalPals/link/server/callsvc/internal/gateway"
	"github.com/DigitalPals/link/server/callsvc/internal/receptionist"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
	"github.com/DigitalPals/link/server/callsvc/internal/wsock"
)

func TestOnlyExplicitStartupSelection(t *testing.T) {
	var route choice
	if route.selected || route.set("auto") == nil || route.set("") == nil || route.set("pixel") != nil || route.set("pixel") == nil ||
		allowed("route pixel") || allowed("invite") || allowed("voice") || !allowed("calls off") || !allowed("sample") || !allowed("watch") || !allowed("timing") ||
		allowed("supervised calls +31687654321 +31612345678") || allowed("supervised") || allowed("compare") || allowed("confirm 0123") {
		t.Fatal("implicit, duplicate or live selection")
	}
}

func TestRejectConflictingRoutesBeforeStartup(t *testing.T) {
	for _, args := range [][]string{
		{"--sms-route=pixel"},
		{"--sms-route=auto"},
		{"--voice-route=pixel", "--pixel-ip=10.42.0.4", "--sms-route=pixel", "--sms-route=pixel"},
		{"--pixel-ip=10.42.0.1"},
		{"--pixel-ip=10.42.0.25"},
		{"--pixel-ip=10.42.2.4"},
		{"--voice-route=pixel"},
		{"--voice-route=pixel", "--pixel-ip=10.42.0.4", "--pixel-ip=10.42.0.5"},
		{"--tailscale-router=10.42.0.30"},
		{"--pixel-ip=10.42.0.4", "--tailscale-router=100.64.0.30"},
		{"--pixel-ip=10.42.0.4", "--tailscale-router=10.42.0.4"},
		{"--pixel-ip=10.42.0.4", "--tailscale-router=10.42.2.30"},
		{"--pixel-ip=10.42.0.4", "--tailscale-router="},
	} {
		if runServe(args) == nil {
			t.Fatal("conflicting startup arguments accepted")
		}
	}
}

func TestPrivateVoiceLog(t *testing.T) {
	var out bytes.Buffer
	l := slog.New(slog.NewJSONHandler(&out, &slog.HandlerOptions{ReplaceAttr: privateVoiceLog}))
	l.Warn("bridge failed", "call_id", "private", "error", "private", "remote", "private", "target", "private")
	if strings.Contains(out.String(), "private") || !strings.Contains(out.String(), "bridge failed") {
		t.Fatal("unsafe event")
	}
	// The Gateway watch's fixed state and durations stay.
	out.Reset()
	l.Warn("gateway calls can't go through the Pixel though it is paired", "gateway_calls", "stale", "bad_for", time.Minute,
		"reason", "private")
	if strings.Contains(out.String(), "private") || !strings.Contains(out.String(), `"gateway_calls":"stale","bad_for":60000000000`) {
		t.Fatalf("watch event %s", out.String())
	}
	// Call timing diagnostics keep fixed enum/numeric fields and drop private ones.
	out.Reset()
	l.Info("gateway pixel call timing", "direction", "in", "call_end", "normal", "ring_ms", 420,
		"two_way_ms", 310, "tap_down_over_40ms", 2, "rtp_jitter_ms", 9, "matched", true, "to_link_underruns", 3, "peer_loss", 5,
		"call_id", "private", "remote", "+31612345678", "device_id", "private")
	if strings.Contains(out.String(), "private") || strings.Contains(out.String(), "+31612345678") ||
		!strings.Contains(out.String(), `"ring_ms":420`) || !strings.Contains(out.String(), `"two_way_ms":310`) ||
		!strings.Contains(out.String(), `"tap_down_over_40ms":2`) || !strings.Contains(out.String(), `"matched":true`) ||
		!strings.Contains(out.String(), `"to_link_underruns":3`) || !strings.Contains(out.String(), `"peer_loss":5`) {
		t.Fatalf("timing event %s", out.String())
	}
	// The receptionist keeps its steps and timings, never its error text.
	out.Reset()
	l.Info("assistant call ended", "call_id", "private", "assistant_result", "message", "assistant_end", "caller_hung_up",
		"ring_to_answer_ms", 9000, "first_audio_ms", 700, "segments", 4, "error", "private", "reason", "private")
	if strings.Contains(out.String(), "private") || !strings.Contains(out.String(), `"assistant_result":"message"`) ||
		!strings.Contains(out.String(), `"ring_to_answer_ms":9000`) || !strings.Contains(out.String(), `"segments":4`) {
		t.Fatalf("assistant event %s", out.String())
	}
	// Suspected spam keeps its action word, the Call-ID check and the
	// read's time, never a Call-ID or an error.
	out.Reset()
	l.Info("suspected spam", "call_id", "private", "spam_action", "assistant", "sip_call_id", "private")
	l.Info("pixel call's sip call-id", "call_id", "private", "spam_matchable", true, "sip_call_id", "private")
	if strings.Contains(out.String(), "private") || !strings.Contains(out.String(), `"spam_action":"assistant"`) ||
		!strings.Contains(out.String(), `"spam_matchable":true`) {
		t.Fatalf("spam event %s", out.String())
	}
	// AI reliability diagnostics keep fixed categories, validated model/config
	// attributes, worker health states and changed AI setting field names,
	// while stripping raw errors, free text, numbers, paths and identifiers.
	out.Reset()
	l.Warn("voicemail recording failed", "voicemail_step", "timeout", "wait_ms", 3000,
		"call_id", "private", "error", "private")
	l.Warn("invalid assistant diagnostic", "assistant_socket", "close 1008 private")
	l.With("assistant_socket", "close 1008").Warn("assistant setup failed", "reason", "private")
	l.Warn("assistant stopped working",
		"call_id", "private", "device_id", "private", "assistant_error_category", "timeout",
		"error", "private", "reason", "private", "remote", "+31699887766", "caller", "private")
	l.Info("AI receptionist available",
		"path", "/etc/link/secrets/private", "openai_api_version", "v1", "openai_models", "gpt-realtime-2.1,gpt-realtime-2.1-mini")
	l.Warn("openai health check failed",
		"openai_probe_source", "probe", "openai_probe_category", "unauthorized",
		"assistant_primary_model", "gpt-realtime-2.1", "duration_ms", 42, "error", "private", "reason", "private")
	l.Warn("openai realtime used fallback",
		"assistant_model", "gpt-realtime-2.1-mini", "assistant_primary_model", "gpt-realtime-2.1",
		"assistant_model_fallback", true, "assistant_tuning_dropped", true,
		"assistant_error_category", "model_refused", "call_id", "private", "error", "private")
	l.Warn("openai availability degraded", "openai_probe_source", "live", "live_ms", 1250, "error", "private")
	l.Warn("transcription monitoring detected issue",
		"worker_health_reason", "worker_heartbeat_lost", "worker_state", "busy",
		"worker_heartbeat_capable", true, "worker_pending_jobs", 2,
		"job_id", "private", "call_id", "private", "error", "private", "reason", "private")
	l.Info("settings changed",
		"device_id", "private", "known_numbers", "+31699887766",
		"ai_settings_changed", "known_numbers,retention_days", "field", "private", "code", "private")
	got := out.String()
	for _, forbidden := range []string{"private", "+31699887766", "99887766"} {
		if strings.Contains(got, forbidden) {
			t.Fatalf("AI diagnostics leaked %q:\n%s", forbidden, got)
		}
	}
	for _, want := range []string{
		`"voicemail_step":"timeout"`,
		`"wait_ms":3000`,
		`"assistant_socket":"close 1008"`,
		`"assistant_error_category":"timeout"`,
		`"openai_api_version":"v1"`,
		`"openai_models":"gpt-realtime-2.1,gpt-realtime-2.1-mini"`,
		`"openai_probe_source":"probe"`,
		`"openai_probe_category":"unauthorized"`,
		`"assistant_primary_model":"gpt-realtime-2.1"`,
		`"assistant_model":"gpt-realtime-2.1-mini"`,
		`"assistant_model_fallback":true`,
		`"assistant_tuning_dropped":true`,
		`"assistant_error_category":"model_refused"`,
		`"openai_probe_source":"live"`,
		`"live_ms":1250`,
		`"worker_health_reason":"worker_heartbeat_lost"`,
		`"worker_state":"busy"`,
		`"worker_heartbeat_capable":true`,
		`"worker_pending_jobs":2`,
		`"ai_settings_changed":"known_numbers,retention_days"`,
	} {
		if !strings.Contains(got, want) {
			t.Fatalf("missing %s in Pixel voice log:\n%s", want, got)
		}
	}
}

type noopReceptionistHandler struct{}

func (noopReceptionistHandler) OnMessage(receptionist.Message)                          {}
func (noopReceptionistHandler) PutThrough(context.Context, receptionist.Screening) bool { return false }
func (noopReceptionistHandler) OnTranscript(receptionist.Segment)                       {}

type failingProbeAssistant struct {
	engine.Assistant
	err error
}

func (a failingProbeAssistant) Probe(context.Context, string) (receptionist.ProbeResult, error) {
	return receptionist.ProbeResult{PrimaryModel: "gpt-realtime-2.1", Duration: 15 * time.Millisecond}, a.err
}

func TestPrivateVoiceLogAICanaryEndToEnd(t *testing.T) {
	const (
		canaryKey    = "example-canary-6c81f17db6c2"
		canaryName   = "MariekeCanary"
		canaryNumber = "+31699887766"
		canaryEcho   = "echoed-close-reason-canary-42"
	)

	var out bytes.Buffer
	pixelLogger := slog.New(slog.NewJSONHandler(&out, &slog.HandlerOptions{
		Level:       slog.LevelInfo,
		ReplaceAttr: privateVoiceLog,
	}))
	prevDefault := slog.Default()
	slog.SetDefault(pixelLogger)
	t.Cleanup(func() { slog.SetDefault(prevDefault) })

	// 1. Startup OpenAI config metadata survives privateVoiceLog without leaking the key or path.
	dir := t.TempDir()
	keyPath := filepath.Join(dir, "openai-api-key")
	if err := os.WriteFile(keyPath, []byte(canaryKey+"\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	gcfg, err := parseOpenAIConfig("gpt-realtime-2.1,gpt-realtime-2.1-mini", "v1", "2m")
	if err != nil {
		t.Fatal(err)
	}
	ast, _, _ := loadOpenAIWithConfig(keyPath, "http://127.0.0.1:8088", gcfg, pixelLogger)
	if ast == nil {
		t.Fatal("expected live assistant")
	}

	// 2. Real receptionist.Prepare fallback (model refusal + dropped tuning) logs safely.
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "Bearer "+canaryKey {
			http.Error(w, "denied", http.StatusForbidden)
			return
		}
		c, err := wsock.Upgrade(w, r, "")
		if err != nil {
			return
		}
		_, data, err := c.ReadMessage()
		if err != nil {
			_ = c.Close()
			return
		}
		var first map[string]any
		_ = json.Unmarshal(data, &first)
		setup, _ := first["session"].(map[string]any)
		model, _ := setup["model"].(string)
		if model == "gpt-realtime-2.1" {
			_ = c.CloseWith(1008, "refused "+canaryEcho+" "+canaryName+" "+canaryNumber)
			return
		}
		if strings.Contains(string(data), `"silence_duration_ms":450`) {
			_ = c.CloseWith(1007, "bad tuning "+canaryEcho+" "+canaryName)
			return
		}
		_ = c.WriteMessage(wsock.Text, []byte(`{"type":"session.updated"}`))
		_, _, _ = c.ReadMessage()
		_ = c.Close()
	}))
	defer srv.Close()

	tuning := receptionist.LiveTuning{SilenceMS: 450}
	sess, err := receptionist.Prepare(context.Background(), receptionist.Config{
		APIKey:  canaryKey,
		LiveURL: "ws" + strings.TrimPrefix(srv.URL, "http"),
		Models:  []string{"gpt-realtime-2.1", "gpt-realtime-2.1-mini"},
		Tuning:  &tuning,
	}, receptionist.CallContext{ContactName: canaryName}, noopReceptionistHandler{})
	if err != nil {
		t.Fatalf("Prepare: %v", err)
	}
	sess.Close()

	// 3. Real engine PatchSettings (known_numbers), OpenAI health probe, and worker health
	// emit privacy-safe diagnostics under privateVoiceLog.
	stateDir := t.TempDir()
	fs, st, err := store.Open(stateDir)
	if err != nil {
		t.Fatal(err)
	}
	now := time.Date(2026, 12, 16, 12, 0, 0, 0, time.UTC)
	devID := contract.DeviceID("dev-22222222222222222222222222222222")
	st.Devices[devID] = &store.Device{
		ID:           devID,
		Name:         canaryName + " Phone",
		Platform:     contract.PlatformAndroid,
		Enabled:      true,
		CreatedAt:    now,
		APITokenHash: contract.HashSecret(contract.NewAPIToken()),
		SIPMD5Cred:   strings.Repeat("b", 32),
	}
	if err := fs.Save(st); err != nil {
		t.Fatal(err)
	}
	ariClient, err := ari.NewHTTPClient(ari.Config{
		BaseURL:  "http://127.0.0.1:1",
		Username: "fixture",
		Password: "fixture",
		App:      contract.StasisApp,
		Logger:   pixelLogger,
	})
	if err != nil {
		t.Fatal(err)
	}
	eng := engine.New(engine.Config{
		Logger: pixelLogger,
		Now:    func() time.Time { return now },
		Assistant: failingProbeAssistant{
			Assistant: ast,
			err:       fmt.Errorf("probe error %s %s: %w", canaryName, canaryNumber, context.DeadlineExceeded),
		},
	}, fs, st, ariClient, nil, nil)
	defer eng.Close()

	if _, err := eng.NewWorkerToken(); err != nil {
		t.Fatal(err)
	}
	enabled := true
	retention := 7
	numbers := []string{canaryNumber}
	ver := eng.Settings().Version
	if _, apiErr := eng.PatchSettings(devID, contract.PatchSettingsRequest{
		Version:      &ver,
		Transcripts:  &contract.TranscriptsPatch{Enabled: &enabled},
		Receptionist: &contract.ReceptionistPatch{Enabled: &enabled},
		AI: &contract.AISettingsPatch{
			KnownNumbers:  &numbers,
			RetentionDays: &retention,
		},
	}); apiErr != nil {
		t.Fatalf("PatchSettings: %+v", apiErr)
	}
	eng.WorkerClaimStart(25*time.Second, true)
	eng.WorkerClaimEnd(nil, true)
	now = now.Add(3 * time.Minute)
	if !eng.ProbeOpenAIOnce(context.Background()) {
		t.Fatal("expected OpenAI probe to run")
	}
	eng.WorkerClaimStart(25*time.Second, true)
	eng.Close()

	logs := out.String()
	for _, canary := range []string{canaryKey, canaryName, canaryNumber, "99887766", canaryEcho, string(devID), keyPath} {
		if strings.Contains(logs, canary) {
			t.Fatalf("canary %q leaked under privateVoiceLog:\n%s", canary, logs)
		}
	}
	for _, want := range []string{
		`"openai_api_version":"v1"`,
		`"openai_models":"gpt-realtime-2.1,gpt-realtime-2.1-mini"`,
		`"msg":"openai realtime used fallback"`,
		`"assistant_model":"gpt-realtime-2.1-mini"`,
		`"assistant_primary_model":"gpt-realtime-2.1"`,
		`"assistant_model_fallback":true`,
		`"assistant_tuning_dropped":true`,
		`"assistant_error_category":"model_refused"`,
		`"ai_settings_changed":"known_numbers,retention_days"`,
		`"msg":"openai health check failed"`,
		`"openai_probe_source":"probe"`,
		`"openai_probe_category":"timeout"`,
		`"msg":"transcription monitoring detected issue"`,
		`"worker_health_reason":"worker_offline"`,
		`"worker_state":"idle"`,
		`"worker_heartbeat_capable":true`,
		`"worker_pending_jobs":0`,
		`"msg":"transcription monitoring recovered"`,
		`"worker_health_reason":"recovered"`,
	} {
		if !strings.Contains(logs, want) {
			t.Fatalf("missing %s in end-to-end Pixel voice log:\n%s", want, logs)
		}
	}
}

// Reach voice startup with a saved active call. Stop at the first simulated
// Asterisk check, before loading a pairing or opening any listeners.
func TestPixelStartupWithSavedCall(t *testing.T) {
	defer slog.SetDefault(slog.Default())
	dir := t.TempDir()
	fs, st, err := store.Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	id := contract.NewCallID()
	st.Calls[id] = &store.Call{ID: id, Direction: contract.DirectionOutbound, State: contract.StateDialing, TrunkChannelID: "out-" + string(id)}
	if err := fs.Save(st); err != nil {
		t.Fatal(err)
	}

	config := filepath.Join(dir, "ari.json")
	if err := os.WriteFile(config, []byte(`{"username":"fixture","password":"fixture"}`), 0600); err != nil {
		t.Fatal(err)
	}
	cli := filepath.Join(dir, "asterisk")
	if err := os.WriteFile(cli, []byte("#!/bin/sh\n: > \"$0.checked\"\nexit 1\n"), 0700); err != nil {
		t.Fatal(err)
	}
	err = runServe([]string{"--voice-route=pixel", "--pixel-ip=10.42.0.77", "--tailscale-router=none", "--state-dir=" + dir,
		"--asterisk-bin=" + cli, "--ari-secret-file=" + config, "--ari-url=http://127.0.0.1:8088",
		"--api-base-url=https://127.0.0.1:8443"})
	if !errors.Is(err, errVoice) || !strings.Contains(err.Error(), "dialplan show globals") {
		t.Fatalf("expected failed startup check, got %v", err)
	}
	if _, err := os.Stat(cli + ".checked"); err != nil {
		t.Fatal("saved call prevented voice startup")
	}
}

func TestPixelAccountNeedsMatchingAuthentication(t *testing.T) {
	account := "pixel-" + strings.Repeat("a", 32)
	output := map[string]string{
		"pjsip list aors": "      Aor:  " + account + "       1\n",
	}
	cli := func(command string) string { return output[command] }
	for _, auth := range []string{"", "No objects found.", "Auth:  " + account + "-auth/other", "Auth:  " + account + "-auth/" + account + "b"} {
		output["pjsip list auths"] = auth
		if voiceAccountLoaded(account, cli) {
			t.Fatal("enabled an account without its authentication object")
		}
	}
	output["pjsip list auths"] = "      Auth:  " + account + "-auth/" + account + "\n"
	if !voiceAccountLoaded(account, cli) {
		t.Fatal("rejected matching account and authentication")
	}
	delete(output, "pjsip list aors")
	if voiceAccountLoaded(account, cli) {
		t.Fatal("enabled an account without its address of record")
	}
}

// Removing the Gateway counts as done only when Asterisk lists no Pixel
// account at all, and it needs an answer to say so.
func TestPixelAccountsGone(t *testing.T) {
	for out, gone := range map[string]bool{
		"":    false, // no answer
		"   ": false,
		"      Aor:  pixel-" + strings.Repeat("a", 32) + "       1\n":                        false,
		"      Aor:  dev-1       1\n      Aor:  pixel-" + strings.Repeat("b", 32) + "   1\n": false,
		"No objects found.\n": true,
		"      Aor:  dev-1       1\n      Aor:  link-gateway-tls  1\n": true,
		"      Aor:  pixel-tone  1\n":                                  true,
	} {
		if voiceAccountsGone(func(string) string { return out }) != gone {
			t.Errorf("%q: want gone=%t", out, gone)
		}
	}
}

// Pairing is refused from the router, the line's box, Link itself, the
// Pixel and each configured Tailscale subnet router.
func TestNotHome(t *testing.T) {
	pixel := netip.MustParseAddr("10.42.0.77")
	got, err := defaultNetwork().notHome(pixel, []string{"10.42.0.30", "10.42.1.4", "10.42.0.30"})
	want := []netip.Addr{netip.MustParseAddr("10.42.0.1"), netip.MustParseAddr("10.42.0.25"), netip.MustParseAddr("10.42.0.66"), pixel,
		netip.MustParseAddr("10.42.0.30"), netip.MustParseAddr("10.42.1.4")}
	if err != nil || !slices.Equal(got, want) {
		t.Fatalf("%v %v", got, err)
	}
	for _, bad := range []string{"", "100.64.0.30", "10.42.2.30", "10.42.0.77", "::ffff:10.42.0.30", "010.42.0.30", "router", "NONE"} {
		if _, err := defaultNetwork().notHome(pixel, []string{bad}); err == nil {
			t.Errorf("%q accepted", bad)
		}
	}
	// The setting is required; none is a choice, and stands alone.
	if _, err := defaultNetwork().notHome(pixel, nil); !errors.Is(err, errRouters) {
		t.Fatalf("missing setting: %v", err)
	}
	if got, err := defaultNetwork().notHome(pixel, []string{"none"}); err != nil || !slices.Equal(got, want[:4]) {
		t.Fatalf("none: %v %v", got, err)
	}
	if _, err := defaultNetwork().notHome(pixel, []string{"none", "10.42.0.30"}); err == nil {
		t.Fatal("none with an address")
	}
	for value, want := range map[string][]string{
		"":                        nil,
		"none":                    {"none"},
		"10.42.0.30":              {"10.42.0.30"},
		"10.42.0.30, 10.42.1.4":   {"10.42.0.30", "10.42.1.4"},
		" 10.42.0.30\t10.42.1.4,": {"10.42.0.30", "10.42.1.4"},
	} {
		if got := routerSetting(value); !slices.Equal(got, want) {
			t.Errorf("%q: %q", value, got)
		}
	}
}

// Link refuses to start the Gateway without the Tailscale router setting.
// The environment gives it; a flag replaces it; with no Pixel it is unused.
func TestTailscaleRouterSettingRequired(t *testing.T) {
	t.Setenv("LINK_TAILSCALE_ROUTERS", "")
	if err := runServe([]string{"--pixel-ip=10.42.0.4"}); !errors.Is(err, errRouters) {
		t.Fatalf("started without the router setting: %v", err)
	}
	// Each of these gets past the router check and stops later, at the
	// missing ARI credentials file.
	dir := t.TempDir()
	base := []string{"--state-dir=" + dir, "--ari-secret-file=" + filepath.Join(dir, "missing-ari.json")}
	for _, c := range []struct {
		env  string
		args []string
	}{
		{"10.42.0.30", []string{"--pixel-ip=10.42.0.4"}},
		{"none", []string{"--pixel-ip=10.42.0.4"}},
		{"", []string{"--pixel-ip=10.42.0.4", "--tailscale-router=none"}},
		{"router", []string{"--pixel-ip=10.42.0.4", "--tailscale-router=10.42.0.30"}},
		{"10.42.0.30", nil},
	} {
		t.Setenv("LINK_TAILSCALE_ROUTERS", c.env)
		if err := runServe(append(append([]string{}, c.args...), base...)); err == nil || errors.Is(err, errRouters) || errors.Is(err, errVoice) {
			t.Fatalf("%+v: %v", c, err)
		}
	}
	t.Setenv("LINK_TAILSCALE_ROUTERS", "router")
	if err := runServe([]string{"--pixel-ip=10.42.0.4"}); !errors.Is(err, errVoice) {
		t.Fatalf("bad setting: %v", err)
	}
}

// The Pixel's address alone opens the listener for pairing. Each route is
// its own choice and needs the address; calls and texts are independent.
func TestGatewayStartupFlags(t *testing.T) {
	pixel := netip.MustParseAddr("10.42.0.77")
	for _, c := range []struct {
		voice, texts bool
		ip           string
		want         startup
		ok           bool
	}{
		{ok: true},
		{ip: "10.42.0.77", want: startup{pixel: pixel}, ok: true},
		{ip: "10.42.1.77", want: startup{pixel: netip.MustParseAddr("10.42.1.77")}, ok: true},
		{texts: true, ip: "10.42.0.77", want: startup{texts: true, pixel: pixel}, ok: true},
		{voice: true, ip: "10.42.0.77", want: startup{voice: true, pixel: pixel}, ok: true},
		{voice: true, texts: true, ip: "10.42.0.77", want: startup{voice: true, texts: true, pixel: pixel}, ok: true},
		{texts: true},
		{voice: true},
		{ip: "10.42.0.1"},
		{ip: "10.42.0.25"},
		{ip: "10.42.0.66"},
		{ip: "10.42.1.255"},
		{ip: "10.42.2.4"},
		{ip: "100.64.0.4"},
		{ip: "::ffff:10.42.0.77"},
		{ip: "010.42.0.77"},
	} {
		got, err := defaultNetwork().gatewayStartup(c.voice, c.texts, c.ip)
		if (err == nil) != c.ok || got != c.want {
			t.Fatalf("%+v: %+v %v", c, got, err)
		}
	}
}

// A listener that can't start stops startup only when a route needs it.
func TestOpenGatewayFailure(t *testing.T) {
	logger := slog.New(slog.NewTextHandler(io.Discard, nil))
	pixel := netip.MustParseAddr("10.42.0.77")
	failed := func(netip.Addr, *gateway.VoiceSetup) (*gateway.Slot, func(), error) {
		return nil, nil, errors.New("no listener")
	}
	voice := func() (*gateway.VoiceSetup, error) { return &gateway.VoiceSetup{}, nil }
	noVoice := func() (*gateway.VoiceSetup, error) { return nil, errVoice }
	for _, c := range []struct {
		gw    startup
		voice func() (*gateway.VoiceSetup, error)
		ok    bool
	}{
		{startup{}, noVoice, true},
		{startup{pixel: pixel}, noVoice, true},
		{startup{pixel: pixel, texts: true}, noVoice, false},
		{startup{pixel: pixel, voice: true}, voice, false},
		{startup{pixel: pixel, voice: true}, noVoice, false},
	} {
		slot, stop, err := openGateway(c.gw, c.voice, failed, logger)
		if (err == nil) != c.ok || slot != nil || c.ok && stop == nil {
			t.Fatalf("%+v: %v", c.gw, err)
		}
		if stop != nil {
			stop()
		}
	}
	// Asterisk is checked only for the voice route.
	var asked *gateway.VoiceSetup
	start := func(_ netip.Addr, v *gateway.VoiceSetup) (*gateway.Slot, func(), error) {
		asked = v
		return nil, nil, errors.New("no listener")
	}
	openGateway(startup{pixel: pixel, texts: true}, noVoice, start, logger)
	if asked != nil {
		t.Fatal("voice set up for texts")
	}
}

// parseSystemdDropIns applies the Environment=, UnsetEnvironment= and
// ExecStart= directives from systemd drop-in files in alphabetical order,
// matching systemd's unit drop-in resolution.
func parseSystemdDropIns(t *testing.T, dropIns map[string]string) (env map[string]string, args []string) {
	t.Helper()
	env = map[string]string{}
	names := make([]string, 0, len(dropIns))
	for name := range dropIns {
		names = append(names, name)
	}
	slices.Sort(names)
	for _, name := range names {
		for _, line := range strings.Split(dropIns[name], "\n") {
			line = strings.TrimSpace(line)
			switch {
			case strings.HasPrefix(line, "Environment="):
				kv := strings.TrimPrefix(line, "Environment=")
				if k, v, ok := strings.Cut(kv, "="); ok {
					env[k] = v
				}
			case strings.HasPrefix(line, "UnsetEnvironment="):
				for _, k := range strings.Fields(strings.TrimPrefix(line, "UnsetEnvironment=")) {
					delete(env, k)
				}
			case strings.HasPrefix(line, "ExecStart="):
				val := strings.TrimSpace(strings.TrimPrefix(line, "ExecStart="))
				if val == "" {
					args = nil
					continue
				}
				fields := strings.Fields(val)
				if len(fields) >= 2 && fields[1] == "serve" {
					args = fields[2:]
				}
			}
		}
	}
	return env, args
}

// writeGatewayCert writes a self-signed ECDSA P-256 cert/key pair with
// IP SAN host into dir and returns its base64url SPKI pin.
func writeGatewayCert(t *testing.T, dir, host string, notBefore, notAfter time.Time) string {
	t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	leaf := &x509.Certificate{
		SerialNumber: big.NewInt(1),
		Subject:      pkix.Name{CommonName: "Link Gateway"},
		NotBefore:    notBefore,
		NotAfter:     notAfter,
		IPAddresses:  []net.IP{net.ParseIP(host)},
	}
	der, err := x509.CreateCertificate(rand.Reader, leaf, leaf, &key.PublicKey, key)
	if err != nil {
		t.Fatal(err)
	}
	parsed, err := x509.ParseCertificate(der)
	if err != nil {
		t.Fatal(err)
	}
	keyDER, err := x509.MarshalECPrivateKey(key)
	if err != nil {
		t.Fatal(err)
	}
	certPEM := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der})
	keyPEM := pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: keyDER})
	if err := os.WriteFile(filepath.Join(dir, "link.crt"), certPEM, 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dir, "link.key"), keyPEM, 0o600); err != nil {
		t.Fatal(err)
	}
	sum := sha256.Sum256(parsed.RawSubjectPublicKeyInfo)
	return base64.RawURLEncoding.EncodeToString(sum[:])
}

// writeFakeAsterisk creates a shell script behaving like Asterisk 22's CLI
// for voiceSetup and dynamic res_pjsip.so reloads of gateway_voice.conf.
func writeFakeAsterisk(t *testing.T, dir, voiceConfPath, globals string) string {
	t.Helper()
	script := filepath.Join(dir, "asterisk")
	body := fmt.Sprintf(`#!/bin/sh
set -eu
cmd="${2:-}"
conf=%q
case "$cmd" in
  "dialplan show globals")
    printf '%%s\n' %q
    ;;
  "module show like codec_opus.so"|"module show like res_srtp.so"|"module show like res_pjsip_header_funcs.so")
    printf 'Module  Description  Use Count  Status\nmod  desc  0  Running\n'
    ;;
  "pjsip show transports")
    printf 'Transport:  link-gateway-tls  tls  0  0  10.42.0.66:5061\n'
    ;;
  "dialplan show from-link-gateway")
    printf '  link-incoming => 6. Stasis(link,pixel)\n'
    ;;
  "module reload res_pjsip.so")
    printf "Module 'res_pjsip.so' reloaded successfully.\n"
    ;;
  "pjsip list aors")
    acct=$(sed -n 's/^\[\(pixel-[0-9a-f]\{32\}\)\](link-gateway-aor)$/\1/p' "$conf" 2>/dev/null || true)
    if [ -n "$acct" ]; then
      printf '      Aor:  %%s  1\n' "$acct"
    else
      printf 'No objects found.\n'
    fi
    ;;
  "pjsip list auths")
    acct=$(sed -n 's/^\[\(pixel-[0-9a-f]\{32\}\)-auth\]$/\1/p' "$conf" 2>/dev/null || true)
    if [ -n "$acct" ]; then
      printf '     Auth:  %%s-auth/%%s\n' "$acct" "$acct"
    else
      printf 'No objects found.\n'
    fi
    ;;
  *)
    printf '\n'
    ;;
esac
`, voiceConfPath, globals)
	if err := os.WriteFile(script, []byte(body), 0o700); err != nil {
		t.Fatal(err)
	}
	return script
}

// Start from an ea75b43-shaped pairing.json, two SMS journals, the live
// asterisk secrets layout and systemd drop-ins (gateway.conf, api-base.conf,
// line-number.conf, tailscale.conf). Startup succeeds and keeps the pairing
// paired with both switches on; removing LINK_VOICE_ROUTE=pixel from
// Asterisk's dialplan globals refuses startup and names the missing global.
func TestLiveShapedGatewayStartup(t *testing.T) {
	defer slog.SetDefault(slog.Default())

	dropIns := map[string]string{
		"api-base.conf":    "[Service]\nEnvironment=LINK_API_BASE_URL=https://10.42.0.66:8443\n",
		"line-number.conf": "[Service]\nEnvironment=LINK_LINE_NUMBER=+31612345678\n",
		"gateway.conf": "[Service]\nExecStart=\n" +
			"ExecStart=/usr/local/bin/link-callsvc serve --voice-route=pixel --sms-route=pixel --pixel-ip=10.42.0.26\n" +
			"ReadWritePaths=/etc/link/secrets/gateway\n" +
			"UnsetEnvironment=LINK_LINE_NUMBER\n",
		"tailscale.conf": "[Service]\nEnvironment=LINK_TAILSCALE_ROUTERS=10.42.1.23,10.42.0.40\n",
	}

	setupLiveDirs := func(t *testing.T, bindIP, globals string) (gwDir, astDir, stateDir, ariFile, fakeAst, account, apiToken string, pairingBefore []byte) {
		t.Helper()
		root := t.TempDir()
		gwDir = filepath.Join(root, "secrets-gateway")
		astDir = filepath.Join(root, "secrets-asterisk")
		stateDir = filepath.Join(root, "state")
		if err := os.Mkdir(gwDir, 0o700); err != nil {
			t.Fatal(err)
		}
		if err := os.Mkdir(astDir, 0o750); err != nil {
			t.Fatal(err)
		}
		if err := os.Mkdir(stateDir, 0o700); err != nil {
			t.Fatal(err)
		}

		pin := writeGatewayCert(t, gwDir, bindIP, time.Now().Add(-time.Hour), time.Now().Add(24*time.Hour))
		var cred, bind [32]byte
		for i := range cred {
			cred[i] = byte(i + 1)
			bind[i] = byte(i + 65)
		}
		account = "pixel-0123456789abcdef0123456789abcdef"
		var pwdBytes [32]byte
		for i := range pwdBytes {
			pwdBytes[i] = byte(i + 129)
		}
		password := base64.RawURLEncoding.EncodeToString(pwdBytes[:])

		// Exact ea75b43 pairing.json shape: Server, Credential, Binding,
		// Enabled{calls:true,sms:true}, Account, Password; no Supervised/Spent.
		type legacyRecord struct {
			Server     string
			Credential [32]byte
			Binding    [32]byte
			Enabled    struct {
				Calls bool `json:"calls"`
				SMS   bool `json:"sms"`
			}
			Account  string `json:",omitempty"`
			Password string `json:",omitempty"`
		}
		var rec legacyRecord
		rec.Server = bindIP + ":9443/" + pin
		rec.Credential = cred
		rec.Binding = bind
		rec.Enabled.Calls = true
		rec.Enabled.SMS = true
		rec.Account = account
		rec.Password = password
		raw, err := json.Marshal(rec)
		if err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(filepath.Join(gwDir, "pairing.json"), raw, 0o600); err != nil {
			t.Fatal(err)
		}
		pairingBefore = raw

		// Active pairing's SMS journal plus a leftover journal from an earlier pairing.
		scope := sha256.Sum256(append(cred[:], bind[:]...))
		emptyJournal := []byte(`{"Incoming":{},"Outgoing":{}}`)
		if err := os.WriteFile(filepath.Join(gwDir, "sms-"+hex.EncodeToString(scope[:])+".json"), emptyJournal, 0o600); err != nil {
			t.Fatal(err)
		}
		oldScope := sha256.Sum256([]byte("earlier-pairing"))
		if err := os.WriteFile(filepath.Join(gwDir, "sms-"+hex.EncodeToString(oldScope[:])+".json"), emptyJournal, 0o600); err != nil {
			t.Fatal(err)
		}

		// Mirror the live /etc/link/secrets/asterisk directory layout.
		for _, name := range []string{
			"gateway.crt", "gateway.key", "gateway_transport.conf", "gateway_voice.conf",
			"mobile_endpoints.conf", "pixel_registration.conf", "line_trunk.conf",
			"ari_users.conf", "test_client.conf",
		} {
			if err := os.WriteFile(filepath.Join(astDir, name), []byte("; fixture\n"), 0o640); err != nil {
				t.Fatal(err)
			}
		}

		// Seed state with one enabled device so GET /v1/gateway can be checked over HTTPS.
		fs, st, err := store.Open(stateDir)
		if err != nil {
			t.Fatal(err)
		}
		apiToken = contract.NewAPIToken()
		devID := contract.DeviceID("dev-11111111111111111111111111111111")
		st.Devices[devID] = &store.Device{
			ID:           devID,
			Name:         "Test Phone",
			Platform:     contract.PlatformAndroid,
			Enabled:      true,
			CreatedAt:    time.Now().UTC(),
			APITokenHash: contract.HashSecret(apiToken),
			SIPMD5Cred:   strings.Repeat("a", 32),
		}
		if err := fs.Save(st); err != nil {
			t.Fatal(err)
		}

		ariFile = filepath.Join(root, "ari.json")
		if err := os.WriteFile(ariFile, []byte(`{"username":"fixture","password":"fixture"}`), 0o600); err != nil {
			t.Fatal(err)
		}
		fakeAst = writeFakeAsterisk(t, root, filepath.Join(astDir, "gateway_voice.conf"), globals)
		return gwDir, astDir, stateDir, ariFile, fakeAst, account, apiToken, pairingBefore
	}

	hookGateway := func(t *testing.T, gwDir, astDir, bindIP string) {
		t.Helper()
		origDir, origAst, origListen := gatewayDir, gatewayAsteriskDir, gatewayListen
		gatewayDir = gwDir
		gatewayAsteriskDir = astDir
		gatewayListen = func(network, address string) (net.Listener, error) {
			if network != "tcp4" || address != bindIP+":9443" {
				t.Errorf("Gateway bind = %s %s, want tcp4 %s:9443", network, address, bindIP)
			}
			return net.Listen(network, "127.0.0.1:0")
		}
		t.Cleanup(func() {
			gatewayDir, gatewayAsteriskDir, gatewayListen = origDir, origAst, origListen
		})
	}

	for _, tc := range []struct {
		name           string
		keepLineNumber bool
		customLAN      bool
	}{
		{name: "dropins_unset_line_number", keepLineNumber: false},
		{name: "dropins_with_inherited_line_number", keepLineNumber: true},
		{name: "configured_lan_separate_gateway_bind", customLAN: true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			env, baseArgs := parseSystemdDropIns(t, dropIns)
			bindIP, pixel := "10.42.0.66", "10.42.0.26"
			if tc.customLAN {
				bindIP, pixel = "192.168.30.6", "192.168.30.27"
				env["LINK_API_BASE_URL"] = "https://192.168.30.5:8443"
				env["LINK_TAILSCALE_ROUTERS"] = "192.168.30.1"
				t.Setenv("LINK_HOME_LAN", "192.168.30.0/24")
				t.Setenv("LINK_GATEWAY_BIND_IP", bindIP)
				t.Setenv(phonesNotHomeEnv, "192.168.30.1,192.168.30.254")
				for i, arg := range baseArgs {
					if strings.HasPrefix(arg, "--pixel-ip=") {
						baseArgs[i] = "--pixel-ip=" + pixel
					}
				}
			}
			if tc.keepLineNumber {
				env["LINK_LINE_NUMBER"] = "+31612345678"
			}
			t.Setenv("LINK_API_BASE_URL", env["LINK_API_BASE_URL"])
			t.Setenv("LINK_LINE_NUMBER", env["LINK_LINE_NUMBER"])
			t.Setenv("LINK_TAILSCALE_ROUTERS", env["LINK_TAILSCALE_ROUTERS"])

			gwDir, astDir, stateDir, ariFile, fakeAst, account, apiToken, pairingBefore := setupLiveDirs(
				t, bindIP, "   LINK_VOICE_ROUTE=pixel\n   LINK_ROUTING_MODE=stasis\n",
			)
			hookGateway(t, gwDir, astDir, bindIP)

			// Reserve a free loopback port for the device HTTPS API.
			probeLis, err := net.Listen("tcp4", "127.0.0.1:0")
			if err != nil {
				t.Fatal(err)
			}
			httpsAddr := probeLis.Addr().String()
			probeLis.Close()

			// Keep the Unix socket path short enough for Linux sun_path (108 bytes).
			sockDir, err := os.MkdirTemp("", "link-gw-*")
			if err != nil {
				t.Fatal(err)
			}
			t.Cleanup(func() { _ = os.RemoveAll(sockDir) })
			adminSock := filepath.Join(sockDir, "a.sock")
			args := append([]string{}, baseArgs...)
			args = append(args,
				"--listen="+httpsAddr,
				"--admin-socket="+adminSock,
				"--state-dir="+stateDir,
				"--ari-secret-file="+ariFile,
				"--ari-url=http://127.0.0.1:1",
				"--asterisk-bin="+fakeAst,
				"--sip-endpoints-file="+filepath.Join(astDir, "mobile_endpoints.conf"),
				"--apns-config="+filepath.Join(stateDir, "absent-apns.json"),
				"--fcm-service-account="+filepath.Join(stateDir, "absent-fcm.json"),
			)

			ctx, cancel := context.WithCancel(context.Background())
			defer cancel()
			done := make(chan error, 1)
			go func() {
				done <- runServeContext(ctx, args)
			}()

			// Wait for the admin socket to report gateway status.
			var statusLine string
			deadline := time.Now().Add(5 * time.Second)
			for {
				select {
				case err := <-done:
					t.Fatalf("runServeContext exited early: %v", err)
				default:
				}
				if err := adminDo(adminSock, http.MethodPost, gatewayAdmin, "status", &statusLine); err == nil {
					break
				}
				if time.Now().After(deadline) {
					cancel()
					t.Fatalf("timed out waiting for admin socket; serve err=%v", <-done)
				}
				time.Sleep(20 * time.Millisecond)
			}
			if !strings.HasPrefix(statusLine, "paired | ") || !strings.Contains(statusLine, "enabled calls=true sms=true") {
				t.Fatalf("unexpected gateway status line: %q", statusLine)
			}

			// Verify GET /v1/gateway over HTTPS stays paired with both switches on.
			httpClient := &http.Client{
				Timeout: 5 * time.Second,
				Transport: &http.Transport{
					TLSClientConfig: &tls.Config{InsecureSkipVerify: true},
				},
			}
			req, err := http.NewRequest(http.MethodGet, "https://"+httpsAddr+contract.PathGateway, nil)
			if err != nil {
				t.Fatal(err)
			}
			req.Header.Set("Authorization", "Bearer "+apiToken)
			resp, err := httpClient.Do(req)
			if err != nil {
				t.Fatalf("GET /v1/gateway: %v", err)
			}
			defer resp.Body.Close()
			if resp.StatusCode != http.StatusOK {
				t.Fatalf("GET /v1/gateway status %d", resp.StatusCode)
			}
			var gwStatus contract.GatewayStatus
			if err := json.NewDecoder(resp.Body).Decode(&gwStatus); err != nil {
				t.Fatalf("decode gateway status: %v", err)
			}
			if gwStatus.State != contract.GatewayPaired ||
				!gwStatus.Switches.Calls || !gwStatus.Switches.SMS ||
				!gwStatus.Selected.Calls || !gwStatus.Selected.SMS {
				t.Fatalf("unexpected GET /v1/gateway: %+v", gwStatus)
			}

			// Keep the pairing unchanged and limit the account to the configured Pixel.
			pairingAfter, err := os.ReadFile(filepath.Join(gwDir, "pairing.json"))
			if err != nil || !bytes.Equal(pairingAfter, pairingBefore) {
				t.Fatalf("pairing.json changed on startup (err=%v)", err)
			}
			voiceConf, err := os.ReadFile(filepath.Join(astDir, "gateway_voice.conf"))
			if err != nil || !strings.Contains(string(voiceConf), "["+account+"](link-gateway-endpoint)") ||
				!strings.Contains(string(voiceConf), "permit="+pixel+"/32") {
				t.Fatalf("gateway_voice.conf not written for paired account (err=%v)", err)
			}

			cancel()
			if err := <-done; err != nil {
				t.Fatalf("shutdown returned error: %v", err)
			}
		})
	}

	t.Run("missing_pixel_voice_global_refused_with_reason", func(t *testing.T) {
		env, baseArgs := parseSystemdDropIns(t, dropIns)
		t.Setenv("LINK_API_BASE_URL", env["LINK_API_BASE_URL"])
		t.Setenv("LINK_LINE_NUMBER", "")
		t.Setenv("LINK_TAILSCALE_ROUTERS", env["LINK_TAILSCALE_ROUTERS"])

		// Default extensions.conf globals: LINK_ROUTING_MODE=stasis
		// without LINK_VOICE_ROUTE=pixel.
		gwDir, astDir, stateDir, ariFile, fakeAst, _, _, pairingBefore := setupLiveDirs(
			t, "10.42.0.66", "   LINK_ROUTING_MODE=stasis\n",
		)
		hookGateway(t, gwDir, astDir, "10.42.0.66")

		args := append([]string{}, baseArgs...)
		args = append(args,
			"--listen=127.0.0.1:0",
			"--admin-socket="+filepath.Join(stateDir, "admin.sock"),
			"--state-dir="+stateDir,
			"--ari-secret-file="+ariFile,
			"--ari-url=http://127.0.0.1:1",
			"--asterisk-bin="+fakeAst,
			"--sip-endpoints-file="+filepath.Join(astDir, "mobile_endpoints.conf"),
		)
		err := runServeContext(context.Background(), args)
		if !errors.Is(err, errVoice) || !strings.Contains(err.Error(), "LINK_VOICE_ROUTE=pixel") {
			t.Fatalf("expected LINK_VOICE_ROUTE=pixel diagnostic, got %v", err)
		}
		if after, readErr := os.ReadFile(filepath.Join(gwDir, "pairing.json")); readErr != nil || !bytes.Equal(after, pairingBefore) {
			t.Fatalf("pairing.json altered after refused startup (err=%v)", readErr)
		}
	})
}

// Every errVoice path names which check failed without printing secrets.
func TestErrVoiceExplainsEachCheck(t *testing.T) {
	assertReason := func(t *testing.T, err error, wantSubstr string, forbidden ...string) {
		t.Helper()
		if !errors.Is(err, errVoice) {
			t.Fatalf("got %v, want errors.Is(errVoice)", err)
		}
		msg := err.Error()
		if msg == errVoice.Error() {
			t.Fatalf("bare errVoice without check detail: %q", msg)
		}
		if !strings.Contains(msg, wantSubstr) {
			t.Fatalf("got %q, want substring %q", msg, wantSubstr)
		}
		for _, secret := range forbidden {
			if secret != "" && strings.Contains(msg, secret) {
				t.Fatalf("error %q leaked forbidden value %q", msg, secret)
			}
		}
	}

	// Flag / gatewayStartup / pixelAddress / notHome checks.
	t.Run("flags_and_env", func(t *testing.T) {
		var c choice
		assertReason(t, c.set("auto"), "--route must be pixel")
		if err := c.set("pixel"); err != nil {
			t.Fatal(err)
		}
		assertReason(t, c.set("pixel"), "--route set more than once")

		t.Setenv("LINK_TAILSCALE_ROUTERS", "10.42.1.23,10.42.0.40")
		t.Setenv("LINK_LINE_NUMBER", "")
		cases := []struct {
			name      string
			args      []string
			want      string
			flagParse bool // flag.FlagSet.Parse formats callback errors with %v
		}{
			{"bad_voice_route", []string{"--voice-route=auto"}, "--voice-route must be pixel", true},
			{"dup_voice_route", []string{"--voice-route=pixel", "--voice-route=pixel"}, "--voice-route set more than once", true},
			{"bad_sms_route", []string{"--sms-route=auto"}, "--sms-route must be pixel", true},
			{"dup_sms_route", []string{"--sms-route=pixel", "--sms-route=pixel"}, "--sms-route set more than once", true},
			{"empty_pixel_ip", []string{"--pixel-ip="}, "--pixel-ip must not be empty", true},
			{"dup_pixel_ip", []string{"--pixel-ip=10.42.0.26", "--pixel-ip=10.42.0.27"}, "--pixel-ip set more than once", true},
			{"positional_arg", []string{"extra"}, "unexpected positional arguments", false},
			{"voice_without_pixel", []string{"--voice-route=pixel"}, "--voice-route requires --pixel-ip", false},
			{"sms_without_pixel", []string{"--sms-route=pixel"}, "--sms-route requires --pixel-ip", false},
			{"both_without_pixel", []string{"--voice-route=pixel", "--sms-route=pixel"}, "--voice-route and --sms-route require --pixel-ip", false},
			{"non_canonical_pixel", []string{"--pixel-ip=010.42.0.26"}, "canonical IPv4", false},
			{"outside_lan_pixel", []string{"--pixel-ip=10.42.2.26"}, "outside the home LAN", false},
			{"reserved_pixel_link", []string{"--pixel-ip=10.42.0.66"}, "reserved network or Link address", false},
			{"reserved_pixel_25", []string{"--pixel-ip=10.42.0.25"}, "reserved network or Link address", false},
			{"router_without_pixel", []string{"--tailscale-router=10.42.0.40"}, "--tailscale-router requires --pixel-ip", false},
			{"router_none_with_ip", []string{"--pixel-ip=10.42.0.26", "--tailscale-router=none", "--tailscale-router=10.42.0.40"}, "cannot combine none", false},
			{"router_invalid", []string{"--pixel-ip=10.42.0.26", "--tailscale-router=secret-token-value"}, "canonical IPv4", false},
			{"router_outside_lan", []string{"--pixel-ip=10.42.0.26", "--tailscale-router=100.64.0.30"}, "outside the home LAN", false},
			{"router_equals_pixel", []string{"--pixel-ip=10.42.0.26", "--tailscale-router=10.42.0.26"}, "must not equal --pixel-ip", false},
		}
		for _, tc := range cases {
			t.Run(tc.name, func(t *testing.T) {
				err := runServeContext(context.Background(), tc.args)
				if tc.flagParse {
					if err == nil || !strings.Contains(err.Error(), errVoice.Error()) || !strings.Contains(err.Error(), tc.want) {
						t.Fatalf("got %v, want %q and %q", err, errVoice.Error(), tc.want)
					}
					return
				}
				assertReason(t, err, tc.want, "secret-token-value", "+31612345678")
			})
		}
	})

	// voiceSetup and publish checks.
	t.Run("voice_setup_checks", func(t *testing.T) {
		pixel := netip.MustParseAddr("10.42.0.26")
		stateDir := t.TempDir()
		_, err := voiceSetup(pixel, "", stateDir)
		assertReason(t, err, "--asterisk-bin")

		toneDir := t.TempDir()
		if err := os.Mkdir(filepath.Join(toneDir, "pixel-tone"), 0o700); err != nil {
			t.Fatal(err)
		}
		_, err = voiceSetup(pixel, "/bin/true", toneDir)
		assertReason(t, err, "pixel-tone")

		makeCLI := func(t *testing.T, script string) string {
			t.Helper()
			p := filepath.Join(t.TempDir(), "asterisk")
			if err := os.WriteFile(p, []byte("#!/bin/sh\n"+script+"\n"), 0o700); err != nil {
				t.Fatal(err)
			}
			return p
		}
		voiceCases := []struct {
			name   string
			script string
			want   string
		}{
			{"cli_error", `exit 1`, "did not respond to dialplan show globals"},
			{"no_stasis", `echo LINK_VOICE_ROUTE=pixel`, "LINK_ROUTING_MODE=stasis"},
			{"no_pixel_route", `echo LINK_ROUTING_MODE=stasis`, "LINK_VOICE_ROUTE=pixel"},
			{"no_opus", `case "$2" in "dialplan show globals") printf "LINK_ROUTING_MODE=stasis\nLINK_VOICE_ROUTE=pixel\n";; "module show like codec_opus.so") echo "0 modules";; esac`, "codec_opus.so"},
			{"no_srtp", `case "$2" in "dialplan show globals") printf "LINK_ROUTING_MODE=stasis\nLINK_VOICE_ROUTE=pixel\n";; "module show like codec_opus.so") echo Running;; "module show like res_srtp.so") echo "0 modules";; esac`, "res_srtp.so"},
			{"no_header_funcs", `case "$2" in "dialplan show globals") printf "LINK_ROUTING_MODE=stasis\nLINK_VOICE_ROUTE=pixel\n";; "module show like codec_opus.so"|"module show like res_srtp.so") echo Running;; "module show like res_pjsip_header_funcs.so") echo "0 modules";; esac`, "res_pjsip_header_funcs.so"},
			{"no_transport", `case "$2" in "dialplan show globals") printf "LINK_ROUTING_MODE=stasis\nLINK_VOICE_ROUTE=pixel\n";; "module show like"*) echo Running;; "pjsip show transports") echo "transport-tcp";; esac`, "link-gateway-tls"},
			{"no_from_gateway", `case "$2" in "dialplan show globals") printf "LINK_ROUTING_MODE=stasis\nLINK_VOICE_ROUTE=pixel\n";; "module show like"*) echo Running;; "pjsip show transports") echo link-gateway-tls;; "dialplan show from-link-gateway") echo "empty";; esac`, "Stasis(link,pixel)"},
		}
		for _, tc := range voiceCases {
			t.Run(tc.name, func(t *testing.T) {
				_, err := voiceSetup(pixel, makeCLI(t, tc.script), stateDir)
				assertReason(t, err, tc.want)
			})
		}

		// publish checks: reload failure, account not loaded, account lingers on disable.
		astDir := t.TempDir()
		origAst := gatewayAsteriskDir
		gatewayAsteriskDir = astDir
		t.Cleanup(func() { gatewayAsteriskDir = origAst })

		account := "pixel-fedcba9876543210fedcba9876543210"
		password := base64.RawURLEncoding.EncodeToString(bytes.Repeat([]byte{0x42}, 32))

		reloadFailCLI := makeCLI(t, `case "$2" in
"dialplan show globals") printf "LINK_ROUTING_MODE=stasis\nLINK_VOICE_ROUTE=pixel\n";;
"module show like"*) echo Running;;
"pjsip show transports") echo link-gateway-tls;;
"dialplan show from-link-gateway") echo "Stasis(link,pixel)";;
"module reload res_pjsip.so") echo "No such module";;
esac`)
		setup, err := voiceSetup(pixel, reloadFailCLI, stateDir)
		if err != nil {
			t.Fatal(err)
		}
		assertReason(t, setup.Publish(account, password), "failed to reload res_pjsip.so", account, password)

		notLoadedCLI := makeCLI(t, `case "$2" in
"dialplan show globals") printf "LINK_ROUTING_MODE=stasis\nLINK_VOICE_ROUTE=pixel\n";;
"module show like"*) echo Running;;
"pjsip show transports") echo link-gateway-tls;;
"dialplan show from-link-gateway") echo "Stasis(link,pixel)";;
"module reload res_pjsip.so") echo "Module 'res_pjsip.so' reloaded successfully.";;
"pjsip list aors"|"pjsip list auths") echo "No objects found.";;
esac`)
		setup, err = voiceSetup(pixel, notLoadedCLI, stateDir)
		if err != nil {
			t.Fatal(err)
		}
		assertReason(t, setup.Publish(account, password), "did not load Pixel PJSIP account and auth", account, password)

		lingeringCLI := makeCLI(t, fmt.Sprintf(`case "$2" in
"dialplan show globals") printf "LINK_ROUTING_MODE=stasis\nLINK_VOICE_ROUTE=pixel\n";;
"module show like"*) echo Running;;
"pjsip show transports") echo link-gateway-tls;;
"dialplan show from-link-gateway") echo "Stasis(link,pixel)";;
"module reload res_pjsip.so") echo "Module 'res_pjsip.so' reloaded successfully.";;
"pjsip list aors") echo "      Aor:  %s  1";;
esac`, account))
		setup, err = voiceSetup(pixel, lingeringCLI, stateDir)
		if err != nil {
			t.Fatal(err)
		}
		assertReason(t, setup.Publish("", ""), "still lists a Pixel PJSIP account", account, password)
	})

	// openGateway propagates gateway.StartWithListener diagnostics (cert, perms, pairing.json, flock).
	t.Run("gateway_start_checks", func(t *testing.T) {
		logger := slog.New(slog.NewTextHandler(io.Discard, nil))
		pixel := netip.MustParseAddr("10.42.0.26")
		gw := startup{texts: true, pixel: pixel}
		startDir := func(dir string) error {
			_, stop, err := openGateway(gw, nil, func(p netip.Addr, v *gateway.VoiceSetup) (*gateway.Slot, func(), error) {
				return gateway.StartWithListener(dir, defaultNetwork().gatewayServer(), contract.HomeLAN, p, v, func(network, _ string) (net.Listener, error) {
					return net.Listen(network, "127.0.0.1:0")
				})
			}, logger)
			if stop != nil {
				stop()
			}
			return err
		}

		assertReason(t, startDir(filepath.Join(t.TempDir(), "missing")), "gateway secrets directory is missing")

		openPermsDir := filepath.Join(t.TempDir(), "gw")
		if err := os.Mkdir(openPermsDir, 0o755); err != nil {
			t.Fatal(err)
		}
		if err := os.Chmod(openPermsDir, 0o755); err != nil {
			t.Fatal(err)
		}
		assertReason(t, startDir(openPermsDir), "must not be group- or world-accessible")

		noKeyDir := filepath.Join(t.TempDir(), "gw")
		if err := os.Mkdir(noKeyDir, 0o700); err != nil {
			t.Fatal(err)
		}
		assertReason(t, startDir(noKeyDir), "link.key is missing")

		wrongHostDir := filepath.Join(t.TempDir(), "gw")
		if err := os.Mkdir(wrongHostDir, 0o700); err != nil {
			t.Fatal(err)
		}
		writeGatewayCert(t, wrongHostDir, "10.42.0.99", time.Now().Add(-time.Hour), time.Now().Add(time.Hour))
		assertReason(t, startDir(wrongHostDir), "link.crt does not match gateway listener address")

		badPairingDir := filepath.Join(t.TempDir(), "gw")
		if err := os.Mkdir(badPairingDir, 0o700); err != nil {
			t.Fatal(err)
		}
		writeGatewayCert(t, badPairingDir, "10.42.0.66", time.Now().Add(-time.Hour), time.Now().Add(time.Hour))
		if err := os.WriteFile(filepath.Join(badPairingDir, "pairing.json"), []byte("{ }\n"), 0o600); err != nil {
			t.Fatal(err)
		}
		assertReason(t, startDir(badPairingDir), "pairing.json is not canonical JSON")

		lockedDir := filepath.Join(t.TempDir(), "gw")
		if err := os.Mkdir(lockedDir, 0o700); err != nil {
			t.Fatal(err)
		}
		writeGatewayCert(t, lockedDir, "10.42.0.66", time.Now().Add(-time.Hour), time.Now().Add(time.Hour))
		lockFH, err := os.Open(lockedDir)
		if err != nil {
			t.Fatal(err)
		}
		defer lockFH.Close()
		if err := syscall.Flock(int(lockFH.Fd()), syscall.LOCK_EX|syscall.LOCK_NB); err != nil {
			t.Fatal(err)
		}
		assertReason(t, startDir(lockedDir), "already locked")
	})

	// runGateway admin CLI diagnostics.
	t.Run("admin_cli", func(t *testing.T) {
		t.Setenv("LINK_ADMIN_SOCKET", filepath.Join(t.TempDir(), "missing.sock"))
		assertReason(t, runGateway([]string{"status"}), "cannot reach link-callsvc admin socket")
	})
}
