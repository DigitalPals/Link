package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/engine"
	"github.com/DigitalPals/link/server/callsvc/internal/receptionist"
)

const receptionistUsage = "usage: link-callsvc receptionist selftest --caller <wav> [--out <dir>] [--socket <path>]"

// runReceptionist runs `receptionist selftest`: it sends a recorded caller
// to the service's live self-test and writes the report (JSON) and both
// sides of the conversation (WAV) to --out.
func runReceptionist(args []string) error {
	if len(args) < 1 || args[0] != "selftest" {
		return errors.New(receptionistUsage)
	}
	fs := flag.NewFlagSet("receptionist selftest", flag.ContinueOnError)
	sock := fs.String("socket", envOr("LINK_ADMIN_SOCKET", contract.DefaultAdminSocket), "Admin socket path")
	caller := fs.String("caller", "", "Caller recording: 16-bit mono WAV at 16 or 24 kHz, at most 60 s")
	outDir := fs.String("out", ".", "Folder for the report and the conversation")
	if err := fs.Parse(args[1:]); err != nil {
		return err
	}
	if fs.NArg() != 0 || *caller == "" {
		return errors.New(receptionistUsage)
	}
	raw, err := os.ReadFile(*caller)
	if err != nil {
		return err
	}
	pcm, err := receptionist.DecodeWAV16k(raw)
	if err != nil {
		return fmt.Errorf("%s: %w", *caller, err)
	}
	if len(pcm) > contract.MaxSelfTestCallerBytes {
		return fmt.Errorf("%s: longer than 60 s", *caller)
	}
	if err := os.MkdirAll(*outDir, 0o700); err != nil {
		return err
	}

	fmt.Fprintln(os.Stderr, "link-callsvc: self-test running (up to about two minutes)...")
	rep, err := postSelfTest(*sock, pcm)
	if err != nil {
		return err
	}
	stem := filepath.Join(*outDir, "selftest-"+time.Now().Format("20060102-150405"))
	audio := rep.Audio
	rep.Audio = nil
	b, _ := json.MarshalIndent(rep, "", "  ")
	if err := os.WriteFile(stem+".json", append(b, '\n'), 0o600); err != nil {
		return err
	}
	if len(audio) > 0 {
		if err := os.WriteFile(stem+".wav", audio, 0o600); err != nil {
			return err
		}
	}
	fmt.Print(selfTestSummary(rep))
	fmt.Printf("wrote %s.json and %s.wav\n", stem, stem)
	if rep.Result == receptionist.ResultFailed || len(rep.Cleanup) > 0 {
		return errors.New("the self-test failed; see the report")
	}
	return nil
}

func postSelfTest(sock string, pcm []byte) (*engine.SelfTestReport, error) {
	client := &http.Client{
		Timeout: 3 * time.Minute,
		Transport: &http.Transport{DialContext: func(ctx context.Context, _, _ string) (net.Conn, error) {
			var d net.Dialer
			return d.DialContext(ctx, "unix", sock)
		}},
	}
	req, err := http.NewRequest(http.MethodPost, "http://admin"+contract.PathAdminReceptionistSelfTest, bytes.NewReader(pcm))
	if err != nil {
		return nil, err
	}
	req.Header.Set("Content-Type", "application/octet-stream")
	resp, err := client.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	raw, err := io.ReadAll(io.LimitReader(resp.Body, 32<<20))
	if err != nil {
		return nil, err
	}
	if resp.StatusCode != http.StatusOK {
		var er contract.ErrorResponse
		if json.Unmarshal(raw, &er) == nil && er.Error.Code != "" {
			return nil, fmt.Errorf("%s: %s", er.Error.Code, er.Error.Message)
		}
		return nil, fmt.Errorf("self-test: status %d", resp.StatusCode)
	}
	var rep engine.SelfTestReport
	if err := json.Unmarshal(raw, &rep); err != nil {
		return nil, err
	}
	return &rep, nil
}

// selfTestSummary is the outcome and timings, without the conversation.
func selfTestSummary(r *engine.SelfTestReport) string {
	var b strings.Builder
	fmt.Fprintf(&b, "result=%s end=%s model=%s message=%v put_through_asked=%d\n", r.Result, r.EndReason, r.Model,
		r.Message != nil, r.PutThrough)
	fmt.Fprintf(&b, "prepare_ms=%d media_ms=%d greeting_ms=%d caller_ms=%d response_ms=%d first_audio_ms=%d duration_ms=%d\n",
		r.PrepareMS, r.MediaMS, r.GreetingMS, r.CallerMS, r.ResponseMS, r.FirstAudioMS, r.DurationMS)
	if r.Error != "" {
		fmt.Fprintf(&b, "error: %s\n", r.Error)
	}
	for _, c := range r.Cleanup {
		fmt.Fprintf(&b, "cleanup failed: %s\n", c)
	}
	return b.String()
}
