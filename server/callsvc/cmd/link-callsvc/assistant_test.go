package main

import (
	"bytes"
	"log/slog"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestLoadAssistant(t *testing.T) {
	dir := t.TempDir()
	const fakeKey = "example-canary-602dd7a8973e"
	var out bytes.Buffer
	logger := slog.New(slog.NewJSONHandler(&out, nil))

	// No file: unavailable, one line.
	if a := loadAssistant(filepath.Join(dir, "missing"), "http://127.0.0.1:8088", logger); a != nil {
		t.Fatal("assistant without a key")
	}
	if n := strings.Count(out.String(), "\n"); n != 1 || !strings.Contains(out.String(), `"key_file":"missing"`) {
		t.Fatalf("missing key log %q", out.String())
	}

	// Empty or malformed: unavailable.
	for _, body := range []string{"", "\n", "two words\n"} {
		p := filepath.Join(dir, "bad")
		if err := os.WriteFile(p, []byte(body), 0o600); err != nil {
			t.Fatal(err)
		}
		if loadAssistant(p, "http://127.0.0.1:8088", logger) != nil {
			t.Fatalf("assistant with key file %q", body)
		}
	}

	// A good key, trimmed; never in the log.
	p := filepath.Join(dir, "openai-api-key")
	if err := os.WriteFile(p, []byte(fakeKey+"\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	out.Reset()
	if loadAssistant(p, "http://127.0.0.1:8088", logger) == nil {
		t.Fatal("no assistant with a key")
	}
	if !strings.Contains(out.String(), "AI receptionist available") {
		t.Fatalf("log %q", out.String())
	}

	// A key file others can read still works but is flagged.
	if err := os.Chmod(p, 0o644); err != nil {
		t.Fatal(err)
	}
	out.Reset()
	if loadAssistant(p, "http://127.0.0.1:8088", logger) == nil || !strings.Contains(out.String(), "make it 0600") {
		t.Fatalf("open key file log %q", out.String())
	}

	// Asterisk off loopback: refused.
	if loadAssistant(p, "http://10.42.0.66:8088", logger) != nil {
		t.Fatal("assistant with a remote media address")
	}
	if strings.Contains(out.String(), fakeKey) {
		t.Fatal("the key reached the log")
	}

	// The voice samples come with the assistant, on the same key.
	if a, speak := loadOpenAI(filepath.Join(dir, "missing"), "http://127.0.0.1:8088", logger); a != nil || speak != nil {
		t.Fatal("voice samples without a key")
	}
	if err := os.Chmod(p, 0o600); err != nil {
		t.Fatal(err)
	}
	if a, speak := loadOpenAI(p, "http://127.0.0.1:8088", logger); a == nil || speak == nil {
		t.Fatal("no voice samples with a key")
	}
	if _, speak, suggest := loadOpenAIWithConfig(p, "http://10.42.0.66:8088", defaultOpenAIConfig(), logger); speak != nil || suggest == nil {
		t.Fatal("a remote audio address must disable voice samples but leave text suggestions available")
	}
}
