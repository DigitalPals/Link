package main

import (
	"encoding/json"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/engine"
	"github.com/DigitalPals/link/server/callsvc/internal/receptionist"
)

// The CLI sends the caller as 16 kHz samples and writes the report and the
// conversation, 0600, without printing the conversation.
func TestReceptionistSelfTestCLI(t *testing.T) {
	dir := t.TempDir()
	sock := filepath.Join(dir, "admin.sock")
	var got []byte
	ln, err := net.Listen("unix", sock)
	if err != nil {
		t.Fatal(err)
	}
	srv := &http.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != contract.PathAdminReceptionistSelfTest || r.Method != http.MethodPost {
			http.NotFound(w, r)
			return
		}
		got = make([]byte, 0)
		buf := make([]byte, 4096)
		for {
			n, err := r.Body.Read(buf)
			got = append(got, buf[:n]...)
			if err != nil {
				break
			}
		}
		_ = json.NewEncoder(w).Encode(engine.SelfTestReport{Result: receptionist.ResultMessage, Model: "m",
			Message:    &receptionist.Message{Reason: "secret reason"},
			Transcript: []receptionist.Segment{{Speaker: "remote", Text: "secret words"}},
			Audio:      receptionist.EncodeWAV16k(1, make([]byte, 640))})
	})}
	go func() { _ = srv.Serve(ln) }()
	defer srv.Close()

	wav := filepath.Join(dir, "caller.wav")
	if err := os.WriteFile(wav, receptionist.EncodeWAV16k(1, make([]byte, 3200)), 0o600); err != nil {
		t.Fatal(err)
	}
	out := filepath.Join(dir, "out")
	if err := runReceptionist([]string{"selftest", "--socket", sock, "--caller", wav, "--out", out}); err != nil {
		t.Fatal(err)
	}
	if len(got) != 3200 {
		t.Fatalf("sent %d bytes", len(got))
	}
	files, _ := filepath.Glob(filepath.Join(out, "selftest-*"))
	if len(files) != 2 {
		t.Fatalf("files %v", files)
	}
	for _, f := range files {
		info, err := os.Stat(f)
		if err != nil || info.Mode().Perm() != 0o600 {
			t.Fatalf("%s: %v %v", f, info.Mode(), err)
		}
		if strings.HasSuffix(f, ".json") {
			b, _ := os.ReadFile(f)
			if strings.Contains(string(b), "audio_wav") || !strings.Contains(string(b), "secret words") {
				t.Fatalf("report %s", b)
			}
		}
	}
	if !strings.Contains(selfTestSummary(&engine.SelfTestReport{Message: &receptionist.Message{Reason: "secret reason"}}), "message=true") ||
		strings.Contains(selfTestSummary(&engine.SelfTestReport{Message: &receptionist.Message{Reason: "secret reason"}}), "secret") {
		t.Fatal("summary")
	}
	if runReceptionist([]string{"selftest"}) == nil || runReceptionist([]string{"other"}) == nil {
		t.Fatal("usage not enforced")
	}
}
