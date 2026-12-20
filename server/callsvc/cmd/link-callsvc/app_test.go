package main

import (
	"errors"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/DigitalPals/link/server/callsvc/internal/apprelease"
)

// `app publish --app gateway` publishes Link Gateway's release apart from
// the Link app's; the default stays the Link app's.
func TestAppPublishGateway(t *testing.T) {
	state := t.TempDir()
	apk := filepath.Join(t.TempDir(), "gateway.apk")
	if err := os.WriteFile(apk, []byte("PK\x03\x04gateway"), 0o600); err != nil {
		t.Fatal(err)
	}
	publish := func(args ...string) error {
		return runApp(append([]string{"publish", "--state-dir", state, "--apk", apk}, args...))
	}
	if err := publish("--app", "gateway", "--version-code", "16", "--version-name", "0.12.0"); err != nil {
		t.Fatal(err)
	}
	gw, err := apprelease.NewGateway(state).Current()
	if err != nil || gw.VersionCode != 16 || gw.VersionName != "0.12.0" {
		t.Fatalf("gateway release %+v %v", gw, err)
	}
	if _, err := apprelease.New(state).Current(); !errors.Is(err, apprelease.ErrNotPublished) {
		t.Fatal("the Gateway publish made a Link app release")
	}
	if err := publish("--version-code", "40", "--version-name", "0.9.0"); err != nil {
		t.Fatal(err)
	}
	if rel, err := apprelease.New(state).Current(); err != nil || rel.VersionCode != 40 {
		t.Fatal("default is not the Link app")
	}
	for _, args := range [][]string{
		{"--app", "android", "--version-code", "17", "--version-name", "0.12.1"},
		{"--app", "gateway", "--version-code", "16", "--version-name", "0.12.0"}, // Not newer.
		{"--app", "gateway", "--version-code", "17", "--version-name", "0.12.1-debug-x"},
	} {
		if err := publish(args...); err == nil {
			t.Fatalf("%v accepted", args)
		}
	}
	if err := runApp([]string{"show", "--app", "gateway", "--state-dir", state}); err != nil {
		t.Fatal(err)
	}
	if err := runApp([]string{"show", "--app", "gateway", "--state-dir", state, "extra"}); err == nil || !strings.Contains(err.Error(), "usage") {
		t.Fatal("show took an argument")
	}
	if err := runApp([]string{"show", "--app", "other", "--state-dir", state}); err == nil {
		t.Fatal("unknown app accepted")
	}
}
