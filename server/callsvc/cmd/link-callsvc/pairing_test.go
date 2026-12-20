package main

import (
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

func TestConsoleEnrollment(t *testing.T) {
	dir := t.TempDir()
	t.Setenv("PATH", dir)
	// Only the two display options may appear in the encoder's process list.
	fake := `#!/bin/sh
[ "$#" = 2 ] && [ "$1" = -t ] && [ "$2" = ANSIUTF8 ] || exit 1
IFS= read -r uri
printf 'QR %s' "$uri"
`
	if err := os.WriteFile(filepath.Join(dir, "qrencode"), []byte(fake), 0o700); err != nil {
		t.Fatal(err)
	}
	info := contract.EnrollInfo{APIBaseURL: "https://192.168.30.5:8443", SPKIPin: "q3VxTz8LKa2M" + strings.Repeat("X", 31), Code: "7KQ4MZ2X9TPH"}
	uri, err := contract.BuildEnrollURI(info)
	if err != nil {
		t.Fatal(err)
	}
	var w strings.Builder
	if err := printEnrollment(&w, contract.CreateEnrollmentCodeResponse{EnrollURI: uri, Code: info.Code}); err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(w.String(), "Server:     "+info.APIBaseURL) || !strings.Contains(w.String(), "Server key: q3Vx Tz8L Ka2M") ||
		!strings.Contains(w.String(), "Code:       "+info.Code) || !strings.HasSuffix(w.String(), "QR "+uri) {
		t.Fatal("console address, key, code or QR input did not match")
	}
}

func TestPairingResetCommand(t *testing.T) {
	sock := filepath.Join(t.TempDir(), "admin.sock")
	t.Setenv("LINK_ADMIN_SOCKET", sock)
	lis, err := net.Listen("unix", sock)
	if err != nil {
		t.Fatal(err)
	}
	var calls atomic.Int32
	srv := &http.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls.Add(1)
		if r.Method != http.MethodDelete || r.URL.Path != contract.PathAdminPairing || r.ContentLength != 0 {
			http.Error(w, "unexpected request", http.StatusBadRequest)
			return
		}
		w.WriteHeader(http.StatusNoContent)
	})}
	go func() { _ = srv.Serve(lis) }()
	defer srv.Close()
	for _, args := range [][]string{nil, {"show"}, {"reset", "extra"}} {
		if runPairing(args) == nil {
			t.Errorf("accepted unexpected arguments %q", args)
		}
	}
	if err := runPairing([]string{"reset"}); err != nil {
		t.Fatal(err)
	}
	if calls.Load() != 1 {
		t.Fatalf("want exactly one reset, got %d", calls.Load())
	}
}
