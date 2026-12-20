package main

import (
	"encoding/json"
	"io"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

// TestWorkerTokenCommand: `link-callsvc worker token` asks the admin
// socket for a new token and prints only the token on stdout.
func TestWorkerTokenCommand(t *testing.T) {
	sock := filepath.Join(t.TempDir(), "admin.sock")
	lis, err := net.Listen("unix", sock)
	if err != nil {
		t.Fatal(err)
	}
	token := contract.NewWorkerToken()
	calls := 0
	srv := &http.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls++
		if r.Method != http.MethodPost || r.URL.Path != contract.PathAdminWorkerToken {
			http.Error(w, "unexpected", http.StatusNotFound)
			return
		}
		w.WriteHeader(http.StatusCreated)
		_ = json.NewEncoder(w).Encode(contract.AdminWorkerTokenResponse{Token: token})
	})}
	go func() { _ = srv.Serve(lis) }()
	defer srv.Close()

	r, w, err := os.Pipe()
	if err != nil {
		t.Fatal(err)
	}
	stdout := os.Stdout
	os.Stdout = w
	runErr := runWorker([]string{"token", "--socket", sock})
	os.Stdout = stdout
	_ = w.Close()
	out, _ := io.ReadAll(r)
	if runErr != nil {
		t.Fatal(runErr)
	}
	if string(out) != token+"\n" || calls != 1 {
		t.Fatalf("stdout %q after %d calls", out, calls)
	}

	for _, args := range [][]string{nil, {"list"}, {"token", "extra"}} {
		if err := runWorker(args); err == nil || !strings.Contains(err.Error(), "usage") {
			t.Errorf("runWorker(%q) = %v", args, err)
		}
	}
}
