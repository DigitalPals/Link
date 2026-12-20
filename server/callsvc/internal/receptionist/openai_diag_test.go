package receptionist

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/DigitalPals/link/server/callsvc/internal/wsock"
)

func parseLogLines(t *testing.T, raw string) []map[string]any {
	t.Helper()
	var records []map[string]any
	for _, line := range strings.Split(strings.TrimSpace(raw), "\n") {
		if line == "" {
			continue
		}
		var rec map[string]any
		if err := json.Unmarshal([]byte(line), &rec); err != nil {
			t.Fatalf("parse log line %q: %v", line, err)
		}
		records = append(records, rec)
	}
	return records
}

func TestDialLiveFallbackDiagnostics(t *testing.T) {
	checkLeaks(t)

	t.Run("primary_success_logs_nothing", func(t *testing.T) {
		fake := newFakeOpenAI(t)
		var out bytes.Buffer
		logger := slog.New(slog.NewJSONHandler(&out, nil))

		c, err := dialLive(context.Background(), liveSetup{
			URL:    fake.url(),
			APIKey: testKey,
			Models: []string{"gpt-realtime-2.1", "gpt-realtime-2.1-mini"},
			System: "prompt",
			Logger: logger,
		})
		if err != nil {
			t.Fatalf("dialLive: %v", err)
		}
		defer c.close()
		fake.next(t)

		if out.Len() != 0 {
			t.Fatalf("unexpected log on primary success: %s", out.String())
		}
	})

	t.Run("model_fallback_logs_validated_identifiers", func(t *testing.T) {
		fake := newFakeOpenAI(t)
		fake.refuse["gpt-realtime-2.1"] = true
		var out bytes.Buffer
		logger := slog.New(slog.NewJSONHandler(&out, nil))

		c, err := dialLive(context.Background(), liveSetup{
			URL:    fake.url(),
			APIKey: testKey,
			Models: []string{"gpt-realtime-2.1", "gpt-realtime-2.1-mini"},
			System: "prompt",
			Logger: logger,
		})
		if err != nil {
			t.Fatalf("dialLive: %v", err)
		}
		defer c.close()
		fake.next(t)

		recs := parseLogLines(t, out.String())
		if len(recs) != 1 {
			t.Fatalf("got %d logs, want 1: %s", len(recs), out.String())
		}
		rec := recs[0]
		if rec["msg"] != "openai realtime used fallback" ||
			rec["assistant_primary_model"] != "gpt-realtime-2.1" ||
			rec["assistant_model"] != "gpt-realtime-2.1-mini" ||
			rec["assistant_model_fallback"] != true ||
			rec["assistant_tuning_dropped"] != false ||
			rec["assistant_error_category"] != "model_refused" {
			t.Fatalf("unexpected fallback log: %#v", rec)
		}
	})

	t.Run("dropped_tuning_on_primary_logs_fallback", func(t *testing.T) {
		fake := newFakeOpenAI(t)
		fake.refuseSetup = func(model string, setup map[string]any) (int, string) {
			if _, ok := vadConfig(setup)["silence_duration_ms"]; ok {
				return 1007, "Invalid payload echoing CanaryCallerName +31699887766"
			}
			return 0, ""
		}
		var out bytes.Buffer
		logger := slog.New(slog.NewJSONHandler(&out, nil))

		c, err := dialLive(context.Background(), liveSetup{
			URL:    fake.url(),
			APIKey: testKey,
			Models: []string{"gpt-realtime-2.1", "gpt-realtime-2.1-mini"},
			System: "Caller is CanaryCallerName (+31699887766)",
			Tuning: fullTuning,
			Logger: logger,
		})
		if err != nil {
			t.Fatalf("dialLive: %v", err)
		}
		defer c.close()
		fake.next(t)

		logs := out.String()
		for _, canary := range []string{"CanaryCallerName", "+31699887766", "99887766", testKey, "Invalid payload"} {
			if strings.Contains(logs, canary) {
				t.Fatalf("canary %q leaked into fallback log: %s", canary, logs)
			}
		}
		recs := parseLogLines(t, logs)
		if len(recs) != 1 {
			t.Fatalf("got %d logs, want 1: %s", len(recs), logs)
		}
		rec := recs[0]
		if rec["msg"] != "openai realtime used fallback" ||
			rec["assistant_primary_model"] != "gpt-realtime-2.1" ||
			rec["assistant_model"] != "gpt-realtime-2.1" ||
			rec["assistant_model_fallback"] != false ||
			rec["assistant_tuning_dropped"] != true ||
			rec["assistant_error_category"] != "model_invalid_setup" {
			t.Fatalf("unexpected dropped-tuning log: %#v", rec)
		}
	})

	t.Run("combined_model_fallback_and_dropped_tuning", func(t *testing.T) {
		fake := newFakeOpenAI(t)
		fake.refuse["gpt-realtime-2.1"] = true
		fake.refuseSetup = func(model string, setup map[string]any) (int, string) {
			if model == "gpt-realtime-2.1-mini" {
				if _, ok := vadConfig(setup)["silence_duration_ms"]; ok {
					return 1007, "unsupported tuning field"
				}
			}
			return 0, ""
		}
		var out bytes.Buffer
		logger := slog.New(slog.NewJSONHandler(&out, nil))

		c, err := dialLive(context.Background(), liveSetup{
			URL:    fake.url(),
			APIKey: testKey,
			Models: []string{"gpt-realtime-2.1", "gpt-realtime-2.1-mini"},
			System: "prompt",
			Tuning: fullTuning,
			Logger: logger,
		})
		if err != nil {
			t.Fatalf("dialLive: %v", err)
		}
		defer c.close()
		fake.next(t)

		recs := parseLogLines(t, out.String())
		if len(recs) != 1 {
			t.Fatalf("got %d logs, want 1: %s", len(recs), out.String())
		}
		rec := recs[0]
		if rec["assistant_primary_model"] != "gpt-realtime-2.1" ||
			rec["assistant_model"] != "gpt-realtime-2.1-mini" ||
			rec["assistant_model_fallback"] != true ||
			rec["assistant_tuning_dropped"] != true ||
			rec["assistant_error_category"] != "model_refused" {
			t.Fatalf("unexpected combined fallback log: %#v", rec)
		}
	})

	t.Run("failed_fallback_and_unauthorized_log_nothing", func(t *testing.T) {
		fake := newFakeOpenAI(t)
		fake.refuse["gpt-realtime-2.1"] = true
		fake.refuse["gpt-realtime-2.1-mini"] = true
		var out bytes.Buffer
		logger := slog.New(slog.NewJSONHandler(&out, nil))

		if _, err := dialLive(context.Background(), liveSetup{
			URL:    fake.url(),
			APIKey: testKey,
			Models: []string{"gpt-realtime-2.1", "gpt-realtime-2.1-mini"},
			System: "prompt",
			Logger: logger,
		}); err == nil {
			t.Fatal("expected error when all models refused")
		}
		if out.Len() != 0 {
			t.Fatalf("failed fallback must not log success: %s", out.String())
		}

		// Refused API key must never log fallback or leak the key.
		const canaryKey = "example-canary-7bff74930863"
		if _, err := dialLive(context.Background(), liveSetup{
			URL:    fake.url(),
			APIKey: canaryKey,
			Models: []string{"gpt-realtime-2.1", "gpt-realtime-2.1-mini"},
			System: "prompt",
			Logger: logger,
		}); !errors.Is(err, ErrLiveUnauthorized) {
			t.Fatalf("unauthorized: got %v, want ErrLiveUnauthorized", err)
		}
		if out.Len() != 0 {
			t.Fatalf("unauthorized must not log fallback: %s", out.String())
		}
	})
}

func TestPrepareFallbackLogsViaDefaultLoggerWithoutCanaryLeak(t *testing.T) {
	checkLeaks(t)

	const (
		canaryKey    = "example-canary-5cc45a0c1306"
		canaryName   = "MariekeCanary"
		canaryNumber = "+31699887766"
		canaryEcho   = "echoed-close-reason-secret-777"
	)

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
		_ = c.WriteMessage(wsock.Text, []byte(`{"type":"session.updated"}`))
		_, _, _ = c.ReadMessage()
		_ = c.Close()
	}))
	defer srv.Close()

	var out bytes.Buffer
	prevDefault := slog.Default()
	slog.SetDefault(slog.New(slog.NewJSONHandler(&out, nil)))
	t.Cleanup(func() { slog.SetDefault(prevDefault) })

	sess, err := Prepare(context.Background(), Config{
		APIKey:  canaryKey,
		LiveURL: "ws" + strings.TrimPrefix(srv.URL, "http"),
		Models:  []string{"gpt-realtime-2.1", "gpt-realtime-2.1-mini"},
	}, CallContext{ContactName: canaryName}, &recHandler{})
	if err != nil {
		t.Fatalf("Prepare: %v", err)
	}
	defer sess.Close()

	logs := out.String()
	for _, canary := range []string{canaryKey, canaryName, canaryNumber, "99887766", canaryEcho} {
		if strings.Contains(logs, canary) {
			t.Fatalf("canary %q leaked into Prepare fallback logs: %s", canary, logs)
		}
	}
	recs := parseLogLines(t, logs)
	if len(recs) != 1 || recs[0]["msg"] != "openai realtime used fallback" ||
		recs[0]["assistant_primary_model"] != "gpt-realtime-2.1" ||
		recs[0]["assistant_model"] != "gpt-realtime-2.1-mini" ||
		recs[0]["assistant_model_fallback"] != true ||
		recs[0]["assistant_tuning_dropped"] != false {
		t.Fatalf("unexpected Prepare fallback log: %s", logs)
	}
}

func TestLogLiveFallbackRejectsUnsafeModelIdentifiers(t *testing.T) {
	var out bytes.Buffer
	logger := slog.New(slog.NewJSONHandler(&out, nil))

	for _, pair := range [][2]string{
		{"models/gpt-realtime-2.1", "gpt-realtime-2.1-mini"},
		{"gpt-realtime-2.1", "models/gpt-realtime-2.1-mini"},
		{"../secret", "gpt-realtime-2.1-mini"},
		{"gpt-realtime-2.1", "bad model"},
		{"", "gpt-realtime-2.1-mini"},
		{"gpt-realtime-2.1", ""},
	} {
		logLiveFallback(logger, pair[0], pair[1], false, "model_refused")
	}
	if out.Len() != 0 {
		t.Fatalf("unsafe model identifiers were logged: %s", out.String())
	}
}
