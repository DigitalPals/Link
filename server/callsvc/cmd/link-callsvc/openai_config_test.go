package main

import (
	"bytes"
	"context"
	"errors"
	"log/slog"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/internal/receptionist"
)

func TestParseOpenAIConfigDefaultsAndValidation(t *testing.T) {
	cfg, err := parseOpenAIConfig("", "", "")
	if err != nil {
		t.Fatalf("defaults: %v", err)
	}
	if !slices.Equal(cfg.Models, receptionist.DefaultModels) || cfg.APIVersion != receptionist.DefaultLiveAPIVersion ||
		cfg.LiveURL != receptionist.DefaultLiveURL || cfg.CheckInterval != 0 {
		t.Fatalf("unexpected defaults: %+v", cfg)
	}

	cfg, err = parseOpenAIConfig("gpt-realtime-test, gpt-realtime-2.1", "v1", "2m")
	if err != nil {
		t.Fatalf("custom config: %v", err)
	}
	if !slices.Equal(cfg.Models, []string{"gpt-realtime-test", "gpt-realtime-2.1"}) || cfg.APIVersion != "v1" ||
		cfg.LiveURL != "wss://api.openai.com/v1/realtime" ||
		cfg.CheckInterval != 2*time.Minute {
		t.Fatalf("unexpected custom config: %+v", cfg)
	}

	// Reject unsafe models, untrusted hosts/versions, and out-of-range check intervals.
	for _, tc := range []struct {
		name, models, ver, interval string
	}{
		{"model_with_slash", "models/gpt-realtime-2.1", "", ""},
		{"duplicate_model", "gpt-realtime-2.1,gpt-realtime-2.1", "", ""},
		{"trailing_comma", "gpt-realtime-2.1,", "", ""},
		{"bad_api_version", "", "v2", ""},
		{"host_injection", "", "wss://evil.example/ws", ""},
		{"interval_too_short", "", "", "10s"},
		{"interval_too_long", "", "", "2h"},
		{"interval_negative", "", "", "-1m"},
		{"interval_garbage", "", "", "soon"},
	} {
		if _, err := parseOpenAIConfig(tc.models, tc.ver, tc.interval); !errors.Is(err, errOpenAIConfig) {
			t.Errorf("%s: got %v, want errOpenAIConfig", tc.name, err)
		}
	}
}

func TestOpenAIConfigPrecedenceAndStartupRejection(t *testing.T) {
	dir := t.TempDir()
	base := []string{"--state-dir=" + dir, "--ari-secret-file=" + filepath.Join(dir, "missing-ari.json")}

	// Invalid env var stops startup cleanly before touching ARI.
	t.Setenv(openaiAPIVersionEnv, "v2")
	t.Setenv(openaiModelsEnv, "")
	t.Setenv(openaiCheckIntervalEnv, "")
	if err := runServeContext(context.Background(), base); !errors.Is(err, errOpenAIConfig) {
		t.Fatalf("invalid env api version: got %v, want errOpenAIConfig", err)
	}

	// Explicit CLI flag overrides invalid env var and reaches ARI startup.
	args := append([]string{"--openai-api-version=v1", "--openai-models=gpt-realtime-test,gpt-realtime-2.1", "--openai-check-interval=3m"}, base...)
	err := runServeContext(context.Background(), args)
	if err == nil || errors.Is(err, errOpenAIConfig) || !strings.Contains(err.Error(), "read ARI credentials") {
		t.Fatalf("flag override: got %v, want startup to pass openai config check", err)
	}

	// Invalid CLI flag fails startup even when env var is valid.
	t.Setenv(openaiAPIVersionEnv, "v1")
	t.Setenv(openaiModelsEnv, "gpt-realtime-2.1")
	args = append([]string{"--openai-models=../escape"}, base...)
	if err := runServeContext(context.Background(), args); !errors.Is(err, errOpenAIConfig) {
		t.Fatalf("invalid model flag: got %v, want errOpenAIConfig", err)
	}
}

func TestLoadOpenAIWithConfigLogsMetadataNeverKey(t *testing.T) {
	dir := t.TempDir()
	const fakeKey = "example-canary-13bac6cd707e"
	keyPath := filepath.Join(dir, "openai-api-key")
	if err := os.WriteFile(keyPath, []byte(fakeKey+"\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	cfg, err := parseOpenAIConfig("gpt-realtime-test,gpt-realtime-2.1", "v1", "3m")
	if err != nil {
		t.Fatal(err)
	}
	var out bytes.Buffer
	logger := slog.New(slog.NewJSONHandler(&out, nil))
	a, speak, suggest := loadOpenAIWithConfig(keyPath, "http://127.0.0.1:8088", cfg, logger)
	if a == nil || speak == nil || suggest == nil {
		t.Fatal("expected assistant, voice preview and reply generators")
	}
	logs := out.String()
	if strings.Contains(logs, fakeKey) {
		t.Fatalf("API key leaked into log: %s", logs)
	}
	if !strings.Contains(logs, `"openai_api_version":"v1"`) || !strings.Contains(logs, `"openai_models":"gpt-realtime-test,gpt-realtime-2.1"`) {
		t.Fatalf("missing OpenAI config metadata in log: %s", logs)
	}
}
