package httpapi

import (
	"bufio"
	"context"
	"crypto/tls"
	"encoding/json"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/tlsutil"
)

// headerProbe records the Connection header a handler set when it wrote
// its header; Unwrap lets the handler's ResponseController reach the real
// writer.
type headerProbe struct {
	http.ResponseWriter
	mu         sync.Mutex
	connection []string
	wrote      bool
}

func (p *headerProbe) WriteHeader(code int) {
	p.mu.Lock()
	p.connection, p.wrote = p.Header().Values("Connection"), true
	p.mu.Unlock()
	p.ResponseWriter.WriteHeader(code)
}

func (p *headerProbe) Unwrap() http.ResponseWriter { return p.ResponseWriter }

func (p *headerProbe) Flush() {
	if f, ok := p.ResponseWriter.(http.Flusher); ok {
		f.Flush()
	}
}

// TestSSEConnectionHeaderOnlyOnHTTP1: the event stream sets the hop-by-hop
// Connection header on HTTP/1.1 only; HTTP/2 forbids it.
func TestSSEConnectionHeaderOnlyOnHTTP1(t *testing.T) {
	_, devH, admH := setupHTTPTest(t)
	rec := doReq(admH, http.MethodPost, contract.PathAdminEnrollmentCodes, "", "", contract.CreateEnrollmentCodeRequest{DeviceName: "iPhone Duo"})
	var codeResp contract.CreateEnrollmentCodeResponse
	_ = json.Unmarshal(rec.Body.Bytes(), &codeResp)
	rec = doReq(devH, http.MethodPost, contract.PathEnroll, "10.42.0.55:1234", "", contract.EnrollRequest{
		Code:       codeResp.Code,
		Platform:   contract.PlatformIOS,
		DeviceName: "iPhone Duo",
		AppVersion: "0.1.0",
	})
	if rec.Code != http.StatusCreated {
		t.Fatalf("enroll: %d %s", rec.Code, rec.Body.String())
	}
	var enr contract.EnrollResponse
	_ = json.Unmarshal(rec.Body.Bytes(), &enr)

	for _, h2 := range []bool{false, true} {
		var probe *headerProbe
		var probeMu sync.Mutex
		srv := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			p := &headerProbe{ResponseWriter: w}
			probeMu.Lock()
			probe = p
			probeMu.Unlock()
			devH.ServeHTTP(p, r)
		}))
		srv.EnableHTTP2 = h2
		srv.StartTLS()

		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		req, _ := http.NewRequestWithContext(ctx, http.MethodGet, srv.URL+contract.PathEvents, nil)
		req.Header.Set("Authorization", "Bearer "+enr.Credentials.APIToken)
		resp, err := srv.Client().Do(req)
		if err != nil {
			t.Fatal(err)
		}
		wantProto := 1
		if h2 {
			wantProto = 2
		}
		if resp.ProtoMajor != wantProto || !strings.HasPrefix(resp.Header.Get("Content-Type"), "text/event-stream") {
			body, _ := io.ReadAll(io.LimitReader(resp.Body, 512))
			t.Fatalf("h2=%v: proto %d, status %d, content-type %q: %s", h2, resp.ProtoMajor, resp.StatusCode, resp.Header.Get("Content-Type"), body)
		}
		probeMu.Lock()
		p := probe
		probeMu.Unlock()
		p.mu.Lock()
		got, wrote := p.connection, p.wrote
		p.mu.Unlock()
		switch {
		case !wrote:
			t.Fatalf("h2=%v: header not written", h2)
		case h2 && len(got) != 0:
			t.Fatalf("HTTP/2 stream sets Connection: %v", got)
		case !h2 && (len(got) != 1 || got[0] != "keep-alive"):
			t.Fatalf("HTTP/1.1 stream Connection = %v, want keep-alive", got)
		}
		cancel()
		resp.Body.Close()
		srv.Close()
	}
}

// TestDeviceServerServeTLSNegotiatesHTTP2AndMultiplexesSSE verifies the production
// ServeTLS + Material.ServerTLSConfig wiring negotiates HTTP/2 and serves API
// calls alongside an open SSE stream over a single TCP connection.
func TestDeviceServerServeTLSNegotiatesHTTP2AndMultiplexesSSE(t *testing.T) {
	_, devH, admH := setupHTTPTest(t)
	rec := doReq(admH, http.MethodPost, contract.PathAdminEnrollmentCodes, "", "", contract.CreateEnrollmentCodeRequest{DeviceName: "iPhone H2"})
	var codeResp contract.CreateEnrollmentCodeResponse
	_ = json.Unmarshal(rec.Body.Bytes(), &codeResp)
	rec = doReq(devH, http.MethodPost, contract.PathEnroll, "10.42.0.55:1234", "", contract.EnrollRequest{
		Code:       codeResp.Code,
		Platform:   contract.PlatformIOS,
		DeviceName: "iPhone H2",
		AppVersion: "0.3.0",
	})
	if rec.Code != http.StatusCreated {
		t.Fatalf("enroll: %d %s", rec.Code, rec.Body.String())
	}
	var enr contract.EnrollResponse
	_ = json.Unmarshal(rec.Body.Bytes(), &enr)

	mat, err := tlsutil.LoadOrCreate(t.TempDir(), []string{"127.0.0.1"})
	if err != nil {
		t.Fatal(err)
	}
	rawLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	srv := &http.Server{Handler: devH, TLSConfig: mat.ServerTLSConfig()}
	go func() { _ = srv.ServeTLS(rawLn, "", "") }()
	defer srv.Close()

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
	baseURL := "https://" + rawLn.Addr().String()

	sseCtx, sseCancel := context.WithCancel(context.Background())
	defer sseCancel()
	sseReq, _ := http.NewRequestWithContext(sseCtx, http.MethodGet, baseURL+contract.PathEvents, nil)
	sseReq.Header.Set("Authorization", "Bearer "+enr.Credentials.APIToken)
	sseResp, err := cli.Do(sseReq)
	if err != nil {
		t.Fatal(err)
	}
	defer sseResp.Body.Close()
	if sseResp.ProtoMajor != 2 {
		t.Fatalf("SSE negotiated HTTP/%d, want HTTP/2", sseResp.ProtoMajor)
	}
	if sseResp.Header.Get("Connection") != "" {
		t.Fatalf("RFC 9113 violation: Connection header %q on HTTP/2 SSE", sseResp.Header.Get("Connection"))
	}
	sc := bufio.NewScanner(sseResp.Body)
	for sc.Scan() {
		if sc.Text() == "" {
			break
		}
	}

	req, _ := http.NewRequest(http.MethodGet, baseURL+contract.PathHistory+"?limit=10", nil)
	req.Header.Set("Authorization", "Bearer "+enr.Credentials.APIToken)
	resp, err := cli.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	_, _ = io.Copy(io.Discard, resp.Body)
	resp.Body.Close()
	if resp.StatusCode != http.StatusOK || resp.ProtoMajor != 2 {
		t.Fatalf("history: status=%d proto=%d", resp.StatusCode, resp.ProtoMajor)
	}
	if got := dials.Load(); got != 1 {
		t.Fatalf("tcp dials = %d, want 1 multiplexed HTTP/2 connection", got)
	}
}
