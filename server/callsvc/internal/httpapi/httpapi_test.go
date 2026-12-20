package httpapi

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/ari"
	"github.com/DigitalPals/link/server/callsvc/internal/engine"
	"github.com/DigitalPals/link/server/callsvc/internal/gateway"
	voice "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/sipconf"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

type noopARI struct{}

func (noopARI) RingChannel(context.Context, string) error        { return nil }
func (noopARI) AnswerChannel(context.Context, string) error      { return nil }
func (noopARI) HangupChannel(context.Context, string, int) error { return nil }
func (noopARI) OriginateChannel(context.Context, ari.OriginateParams) (*ari.Channel, error) {
	return &ari.Channel{ID: "out-1"}, nil
}
func (noopARI) GetChannelVariables(context.Context, string, ...string) (map[string]string, error) {
	return nil, ari.ErrNotFound
}
func (noopARI) ListChannels(context.Context) ([]ari.Channel, error) { return nil, nil }
func (noopARI) CreateBridge(context.Context, string) (*ari.Bridge, error) {
	return &ari.Bridge{ID: "br-1"}, nil
}
func (noopARI) GetBridge(context.Context, string) (*ari.Bridge, error)       { return nil, ari.ErrNotFound }
func (noopARI) AddChannelsToBridge(context.Context, string, ...string) error { return nil }
func (noopARI) DestroyBridge(context.Context, string) error                  { return nil }
func (noopARI) ListBridges(context.Context) ([]ari.Bridge, error)            { return nil, nil }
func (noopARI) GetApplication(context.Context, string) (*ari.Application, error) {
	return nil, ari.ErrNotFound
}
func (noopARI) ReloadModule(context.Context, string) error { return nil }

type noopPush struct{ p contract.PushProvider }

func (n noopPush) Provider() contract.PushProvider { return n.p }
func (n noopPush) Send(context.Context, contract.PushTarget, contract.PushMessage) error {
	return nil
}

const (
	testPixelAccount = "pixel-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
	testPixelPeer    = "10.42.0.26:32000"
	testPixelLocal   = "10.42.0.66:5061"
)

type httpPixelVoice struct{}

func (httpPixelVoice) TrunkRegistered(context.Context) (bool, error) { return true, nil }
func (httpPixelVoice) VoiceHealthy() bool                            { return true }
func (httpPixelVoice) Account() string                               { return testPixelAccount }
func (httpPixelVoice) Admit() (gateway.Line, bool) {
	return gateway.Line{Account: testPixelAccount, Peer: testPixelPeer, Local: testPixelLocal, Contact: "c1"}, true
}
func (httpPixelVoice) Alive(gateway.Line) bool { return true }

func pixelInboundEvent(trunkID, caller string, extraVars map[string]string) ari.Event {
	vars := map[string]string{
		"LINK_PEER":         testPixelPeer,
		"LINK_LOCAL":        testPixelLocal,
		"LINK_CALLER":       caller,
		"LINK_CALLER_COUNT": "1",
	}
	for k, v := range extraVars {
		vars[k] = v
	}
	return ari.Event{
		Type:        "StasisStart",
		Application: contract.StasisApp,
		Args:        []string{"pixel"},
		Channel: &ari.Channel{
			ID:          trunkID,
			Name:        "PJSIP/" + testPixelAccount + "-0001",
			Dialplan:    ari.DialplanCEP{Context: "from-link-gateway", Exten: voice.IncomingTarget},
			ChannelVars: vars,
		},
	}
}

func setupHTTPTest(t *testing.T, opts ...DeviceOption) (*engine.Engine, http.Handler, http.Handler) {
	t.Helper()
	dir := t.TempDir()
	fs, st, err := store.Open(filepath.Join(dir, "state"))
	if err != nil {
		t.Fatal(err)
	}
	eng := engine.New(engine.Config{
		Mobile:     httpPixelVoice{},
		Version:    "test",
		APIBaseURL: "https://10.42.0.40:8443",
		SPKIPin:    strings.Repeat("C", 43),
	}, fs, st, noopARI{}, []contract.PushSender{noopPush{contract.PushAPNsVoIP}, noopPush{contract.PushFCM}},
		&sipconf.Writer{Path: filepath.Join(dir, "mobile_endpoints.conf")})
	eng.OnARIConnect(context.Background())
	t.Cleanup(func() { eng.Close() })

	devH, err := NewDeviceHandler(eng, append([]DeviceOption{WithKeepAlive(50 * time.Millisecond)}, opts...)...)
	if err != nil {
		t.Fatal(err)
	}
	admH := NewAdminHandler(eng)
	return eng, devH, admH
}

func doReq(h http.Handler, method, path, remoteAddr, token string, body any) *httptest.ResponseRecorder {
	var rBody *bytes.Reader
	if s, ok := body.(string); ok {
		rBody = bytes.NewReader([]byte(s))
	} else if body != nil {
		b, _ := json.Marshal(body)
		rBody = bytes.NewReader(b)
	} else {
		rBody = bytes.NewReader(nil)
	}
	req := httptest.NewRequest(method, path, rBody)
	req.RemoteAddr = remoteAddr
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	return rec
}

func TestClientNetworkAllowlistAndStrictJSON(t *testing.T) {
	_, devH, _ := setupHTTPTest(t)

	// Public internet IP must receive 403 forbidden even on /v1/health.
	rec := doReq(devH, http.MethodGet, contract.PathHealth, "203.0.113.5:54321", "", nil)
	if rec.Code != http.StatusForbidden {
		t.Fatalf("public IP status = %d, want 403", rec.Code)
	}
	var er contract.ErrorResponse
	_ = json.Unmarshal(rec.Body.Bytes(), &er)
	if er.Error.Code != contract.ErrForbidden {
		t.Fatalf("error code = %s, want forbidden", er.Error.Code)
	}

	// LAN, Tailscale IPv4/IPv6, and loopback are allowed.
	for _, addr := range []string{"127.0.0.1:1234", "10.42.0.55:1234", "100.64.10.2:1234", "[fd7a:115c:a1e0::1]:1234"} {
		rec := doReq(devH, http.MethodGet, contract.PathHealth, addr, "", nil)
		if rec.Code != http.StatusOK {
			t.Errorf("allowed addr %s got %d", addr, rec.Code)
		}
	}

	// Unknown JSON field -> 400 bad_request.
	rec = doReq(devH, http.MethodPost, contract.PathEnroll, "10.42.0.55:1234", "", `{"code":"ABCD","extra":1}`)
	if rec.Code != http.StatusBadRequest {
		t.Fatalf("unknown field status = %d, want 400", rec.Code)
	}

	// Oversized body (> 8 KiB) -> 413 payload_too_large.
	huge := `{"code":"` + strings.Repeat("A", contract.MaxRequestBodyBytes+100) + `"}`
	rec = doReq(devH, http.MethodPost, contract.PathEnroll, "10.42.0.55:1234", "", huge)
	if rec.Code != http.StatusRequestEntityTooLarge {
		t.Fatalf("oversized body status = %d, want 413", rec.Code)
	}

	// Wrong method -> 405 method_not_allowed.
	rec = doReq(devH, http.MethodPost, contract.PathHealth, "10.42.0.55:1234", "", nil)
	if rec.Code != http.StatusMethodNotAllowed {
		t.Fatalf("wrong method status = %d, want 405", rec.Code)
	}
}

func TestEndToEndHTTPAdminAndSSEStream(t *testing.T) {
	eng, devH, admH := setupHTTPTest(t)

	// 1. Admin creates enrollment code.
	rec := doReq(admH, http.MethodPost, contract.PathAdminEnrollmentCodes, "", "", contract.CreateEnrollmentCodeRequest{
		DeviceName: "iPhone Duo",
	})
	if rec.Code != http.StatusCreated {
		t.Fatalf("create code: %d %s", rec.Code, rec.Body.String())
	}
	var codeResp contract.CreateEnrollmentCodeResponse
	_ = json.Unmarshal(rec.Body.Bytes(), &codeResp)

	// 2. Device enrolls over Device API.
	rec = doReq(devH, http.MethodPost, contract.PathEnroll, "10.42.0.55:1234", "", contract.EnrollRequest{
		Code:       codeResp.Code,
		Platform:   contract.PlatformIOS,
		DeviceName: "iPhone Duo",
		AppVersion: "0.1.0",
		Push: &contract.PushRegistration{
			Provider:    contract.PushAPNsVoIP,
			Token:       strings.Repeat("ab", 32),
			Environment: contract.APNsProduction,
		},
	})
	if rec.Code != http.StatusCreated {
		t.Fatalf("enroll: %d %s", rec.Code, rec.Body.String())
	}
	var enr contract.EnrollResponse
	_ = json.Unmarshal(rec.Body.Bytes(), &enr)

	// 3. Open live SSE stream against httptest.Server.
	srv := httptest.NewServer(devH)
	defer srv.Close()

	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	req, _ := http.NewRequestWithContext(ctx, http.MethodGet, srv.URL+contract.PathEvents, nil)
	req.Header.Set("Authorization", "Bearer "+enr.Credentials.APIToken)
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()

	if !strings.HasPrefix(resp.Header.Get("Content-Type"), "text/event-stream") {
		t.Fatalf("content-type = %q", resp.Header.Get("Content-Type"))
	}

	sc := bufio.NewScanner(resp.Body)
	readEvent := func() (string, string) {
		var evType, data string
		for sc.Scan() {
			line := sc.Text()
			if strings.HasPrefix(line, "event: ") {
				evType = strings.TrimPrefix(line, "event: ")
			} else if strings.HasPrefix(line, "data: ") {
				data = strings.TrimPrefix(line, "data: ")
			} else if line == "" && evType != "" {
				return evType, data
			}
		}
		return "", ""
	}

	// Expect initial hello event.
	evType, data := readEvent()
	if evType != string(contract.EventHello) {
		t.Fatalf("first SSE event = %q, want hello", evType)
	}
	var hello contract.HelloEvent
	if err := json.Unmarshal([]byte(data), &hello); err != nil || hello.DeviceID != enr.Device.DeviceID {
		t.Fatalf("bad hello payload: %s err=%v", data, err)
	}

	// Trigger an inbound call -> expect SSE 'call' event.
	eng.HandleARIEvent(context.Background(), pixelInboundEvent("trunk-sse-1", "+31612345678", nil))
	evType, data = readEvent()
	if evType != string(contract.EventCall) {
		t.Fatalf("second SSE event = %q, want call", evType)
	}
	var cv contract.CallView
	if err := json.Unmarshal([]byte(data), &cv); err != nil || cv.Validate() != nil || cv.State != contract.StateRinging {
		t.Fatalf("bad SSE CallView: %s", data)
	}

	// Admin disables device -> expect SSE 'device' event & API returns 403 device_disabled.
	disabled := false
	rec = doReq(admH, http.MethodPatch, contract.DevicePath(contract.PathAdminDevice, enr.Device.DeviceID), "", "", contract.AdminUpdateDeviceRequest{Enabled: &disabled})
	if rec.Code != http.StatusOK {
		t.Fatalf("admin disable: %d %s", rec.Code, rec.Body.String())
	}
	rec = doReq(devH, http.MethodGet, contract.PathDeviceSelf, "10.42.0.55:1234", enr.Credentials.APIToken, nil)
	if rec.Code != http.StatusForbidden {
		t.Fatalf("disabled device status = %d, want 403", rec.Code)
	}

	// Admin revokes device -> SSE stream closes promptly and token becomes 401.
	rec = doReq(admH, http.MethodPost, contract.DevicePath(contract.PathAdminDeviceRevoke, enr.Device.DeviceID), "", "", nil)
	if rec.Code != http.StatusNoContent {
		t.Fatalf("admin revoke: %d", rec.Code)
	}
	rec = doReq(devH, http.MethodGet, contract.PathDeviceSelf, "10.42.0.55:1234", enr.Credentials.APIToken, nil)
	if rec.Code != http.StatusUnauthorized {
		t.Fatalf("revoked device status = %d, want 401", rec.Code)
	}
}

func TestHTTPComplianceCaseInsensitiveBearerNullBodyAndAllowHeader(t *testing.T) {
	_, devH, admH := setupHTTPTest(t)

	// 405 must carry an Allow header.
	req405 := httptest.NewRequest(http.MethodDelete, contract.PathHealth, nil)
	req405.RemoteAddr = "10.42.0.55:1234"
	rec405 := httptest.NewRecorder()
	devH.ServeHTTP(rec405, req405)
	if rec405.Code != http.StatusMethodNotAllowed || rec405.Header().Get("Allow") != http.MethodGet {
		t.Fatalf("405 response: code=%d Allow=%q", rec405.Code, rec405.Header().Get("Allow"))
	}

	// JSON null body must be rejected as 400 bad_request.
	reqNull := httptest.NewRequest(http.MethodPost, contract.PathEnroll, strings.NewReader("null"))
	reqNull.RemoteAddr = "10.42.0.55:1234"
	recNull := httptest.NewRecorder()
	devH.ServeHTTP(recNull, reqNull)
	if recNull.Code != http.StatusBadRequest {
		t.Fatalf("JSON null body status = %d, want 400", recNull.Code)
	}

	// Case-insensitive "bearer " scheme must be accepted.
	codeRec := doReq(admH, http.MethodPost, contract.PathAdminEnrollmentCodes, "", "", contract.CreateEnrollmentCodeRequest{DeviceName: "Case Phone"})
	var codeResp contract.CreateEnrollmentCodeResponse
	_ = json.Unmarshal(codeRec.Body.Bytes(), &codeResp)
	enrRec := doReq(devH, http.MethodPost, contract.PathEnroll, "10.42.0.55:1234", "", contract.EnrollRequest{
		Code: codeResp.Code, Platform: contract.PlatformIOS, DeviceName: "Case Phone", AppVersion: "1.0",
	})
	var enr contract.EnrollResponse
	_ = json.Unmarshal(enrRec.Body.Bytes(), &enr)

	reqBearer := httptest.NewRequest(http.MethodGet, contract.PathDeviceSelf, nil)
	reqBearer.RemoteAddr = "10.42.0.55:1234"
	reqBearer.Header.Set(contract.HeaderAuthorization, "bearer "+enr.Credentials.APIToken)
	recBearer := httptest.NewRecorder()
	devH.ServeHTTP(recBearer, reqBearer)
	if recBearer.Code != http.StatusOK {
		t.Fatalf("lowercase bearer status = %d, want 200", recBearer.Code)
	}
}
