package httpapi

import (
	"bufio"
	"context"
	"crypto/tls"
	"fmt"
	"io"
	"log/slog"
	"net"
	"net/http"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/engine"
	"github.com/DigitalPals/link/server/callsvc/internal/push"
	"github.com/DigitalPals/link/server/callsvc/internal/sipconf"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
	"github.com/DigitalPals/link/server/callsvc/internal/tlsutil"
)

// BenchmarkDeviceTLSWithActiveSSE benchmarks production server wiring (TLSConfig
// + ServeTLS with HTTP/2 ALPN) with an active GET /v1/events SSE stream and a
// concurrent GET /v1/history request, verifying atomic dial counts and protocol headers.
func BenchmarkDeviceTLSWithActiveSSE(b *testing.B) {
	dir := b.TempDir()
	fs, st, err := store.Open(filepath.Join(dir, "state"))
	if err != nil {
		b.Fatal(err)
	}
	now := time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)
	for i := 0; i < 200; i++ {
		cid := contract.CallID(fmt.Sprintf("30000000-0000-4000-8000-%012d", 200-i))
		ts := now.Add(-time.Duration(i+1) * time.Hour)
		st.History = append(st.History, &store.HistoryRecord{
			CallID:    cid,
			Direction: contract.DirectionInbound,
			EndReason: contract.EndCompleted,
			Remote:    contract.RemoteParty{Number: "+31612345678", Presentation: contract.PresentationAllowed},
			Devices:   map[contract.DeviceID]contract.DeviceCallState{},
			StartedAt: ts,
			EndedAt:   ts.Add(time.Minute),
		})
	}
	_ = fs.Save(st)

	mat, err := tlsutil.LoadOrCreate(dir, []string{"127.0.0.1"})
	if err != nil {
		b.Fatal(err)
	}
	eng := engine.New(engine.Config{
		Version:    "bench",
		APIBaseURL: "https://127.0.0.1:8443",
		SPKIPin:    strings.Repeat("B", 43),
		Now:        func() time.Time { return now },
		Logger:     slog.New(slog.NewTextHandler(io.Discard, nil)),
	}, fs, st, &noopARI{}, nil, &sipconf.Writer{Path: filepath.Join(dir, "mobile.conf")}, push.WithBackoff([]time.Duration{time.Millisecond}))
	defer eng.Close()

	code, _ := eng.CreateEnrollmentCode(contract.CreateEnrollmentCodeRequest{DeviceName: "iPhone"})
	enrolled, apiErr := eng.Enroll(context.Background(), "127.0.0.1", contract.EnrollRequest{
		Code:       code.Code,
		Platform:   contract.PlatformIOS,
		DeviceName: "iPhone",
		AppVersion: "0.3.0",
	})
	if apiErr != nil {
		b.Fatal(apiErr)
	}

	h, err := NewDeviceHandler(eng, WithAllowedNetworks([]string{"127.0.0.0/8"}))
	if err != nil {
		b.Fatal(err)
	}

	// Mirror cmd/link-callsvc/main.go wiring: http.Server{TLSConfig: mat.ServerTLSConfig()} + ServeTLS.
	rawLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		b.Fatal(err)
	}
	srv := &http.Server{Handler: h, TLSConfig: mat.ServerTLSConfig()}
	go srv.ServeTLS(rawLn, "", "")
	defer srv.Close()

	baseURL := "https://" + rawLn.Addr().String()

	var dials atomic.Int64
	tr := &http.Transport{
		TLSClientConfig:   &tls.Config{InsecureSkipVerify: true, NextProtos: []string{"h2", "http/1.1"}},
		ForceAttemptHTTP2: true,
		DialContext: func(ctx context.Context, network, addr string) (net.Conn, error) {
			dials.Add(1)
			return (&net.Dialer{}).DialContext(ctx, network, addr)
		},
	}
	defer tr.CloseIdleConnections()
	cli := &http.Client{Transport: tr, Timeout: 5 * time.Second}

	sseCtx, sseCancel := context.WithCancel(context.Background())
	defer sseCancel()
	sseReq, _ := http.NewRequestWithContext(sseCtx, http.MethodGet, baseURL+contract.PathEvents, nil)
	sseReq.Header.Set("Authorization", "Bearer "+enrolled.Credentials.APIToken)
	sseResp, err := cli.Do(sseReq)
	if err != nil {
		b.Fatal(err)
	}
	defer sseResp.Body.Close()
	if sseResp.ProtoMajor == 2 && sseResp.Header.Get("Connection") != "" {
		b.Fatalf("RFC 9113 violation: Connection header %q on HTTP/2 SSE", sseResp.Header.Get("Connection"))
	}
	sc := bufio.NewScanner(sseResp.Body)
	for sc.Scan() {
		if sc.Text() == "" {
			break
		}
	}

	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		req, _ := http.NewRequest(http.MethodGet, baseURL+contract.PathHistory+"?limit=50", nil)
		req.Header.Set("Authorization", "Bearer "+enrolled.Credentials.APIToken)
		resp, err := cli.Do(req)
		if err != nil {
			b.Fatal(err)
		}
		_, _ = io.Copy(io.Discard, resp.Body)
		resp.Body.Close()
		if resp.StatusCode != http.StatusOK {
			b.Fatalf("status %d", resp.StatusCode)
		}
	}
	b.StopTimer()
	b.ReportMetric(float64(dials.Load()), "tcp_dials")
	b.ReportMetric(float64(sseResp.ProtoMajor), "http_proto")
}
