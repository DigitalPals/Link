package httpapi

import (
	"context"
	"encoding/json"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/ari"
	"github.com/DigitalPals/link/server/callsvc/internal/engine"
	"github.com/DigitalPals/link/server/callsvc/internal/receptionist"
	"github.com/DigitalPals/link/server/callsvc/internal/sipconf"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

// heldAssistant prepares nothing until the run ends: a sent call stays
// ringing with device assistant for the whole test.
type heldAssistant struct{ calls chan receptionist.CallContext }

func (h heldAssistant) Prepare(ctx context.Context, call receptionist.CallContext, _ receptionist.Handler) (engine.AssistantSession, error) {
	h.calls <- call
	<-ctx.Done()
	return nil, ctx.Err()
}

type noopMedia struct{}

func (noopMedia) CreateExternalMedia(context.Context, ari.ExternalMediaParams) (*ari.Channel, error) {
	return nil, ari.ErrNotFound
}
func (noopMedia) PlayMedia(context.Context, string, string) error { return nil }

// setupAssistantHTTP is setupHTTPTest with or without an assistant, and
// two enrolled phones.
func setupAssistantHTTP(t *testing.T, withAssistant bool) (*engine.Engine, http.Handler, []string, heldAssistant) {
	t.Helper()
	dir := t.TempDir()
	fs, st, err := store.Open(filepath.Join(dir, "state"))
	if err != nil {
		t.Fatal(err)
	}
	held := heldAssistant{calls: make(chan receptionist.CallContext, 4)}
	cfg := engine.Config{Mobile: httpPixelVoice{}, Version: "test", APIBaseURL: "https://10.42.0.40:8443", SPKIPin: strings.Repeat("C", 43)}
	if withAssistant {
		cfg.Assistant, cfg.Media = held, noopMedia{}
	}
	eng := engine.New(cfg, fs, st, noopARI{}, []contract.PushSender{noopPush{contract.PushAPNsVoIP}, noopPush{contract.PushFCM}},
		&sipconf.Writer{Path: filepath.Join(dir, "mobile_endpoints.conf")})
	eng.OnARIConnect(context.Background())
	t.Cleanup(eng.Close)
	devH, err := NewDeviceHandler(eng)
	if err != nil {
		t.Fatal(err)
	}
	var tokens []string
	for i, p := range []contract.PushRegistration{
		{Provider: contract.PushAPNsVoIP, Token: strings.Repeat("ab", 32), Environment: contract.APNsProduction},
		{Provider: contract.PushFCM, Token: "fcm-token-1"},
	} {
		code, apiErr := eng.CreateEnrollmentCode(contract.CreateEnrollmentCodeRequest{DeviceName: "Phone"})
		if apiErr != nil {
			t.Fatal(apiErr)
		}
		platform := contract.PlatformIOS
		if i == 1 {
			platform = contract.PlatformAndroid
		}
		p := p
		enr, apiErr := eng.Enroll(context.Background(), "10.42.0.55", contract.EnrollRequest{Code: code.Code, Platform: platform,
			DeviceName: "Phone", AppVersion: "0.1.0", Push: &p})
		if apiErr != nil {
			t.Fatal(apiErr)
		}
		tokens = append(tokens, enr.Credentials.APIToken)
	}
	return eng, devH, tokens, held
}

func ringCall(t *testing.T, eng *engine.Engine, trunk string) contract.CallID {
	t.Helper()
	eng.HandleARIEvent(context.Background(), pixelInboundEvent(trunk, "+31612345678", nil))
	for _, c := range eng.AdminListCalls().Calls {
		if c.State == contract.StateRinging {
			return c.CallID
		}
	}
	t.Fatal("no ringing call")
	return ""
}

func assistantPath(id contract.CallID) string {
	return strings.Replace(contract.PathCallAssistant, "{call_id}", string(id), 1)
}

func errorBody(t *testing.T, b []byte) contract.ErrorBody {
	t.Helper()
	var er contract.ErrorResponse
	if err := json.Unmarshal(b, &er); err != nil {
		t.Fatalf("error body %s: %v", b, err)
	}
	return er.Error
}

// TestSendToAssistantHTTP: POST /v1/calls/{call_id}/assistant decodes its
// body strictly, checks first_name, and answers 200 with the call (still
// ringing, device assistant) and repeats; answer and decline are 409
// while it connects. The name goes to the prompt only.
func TestSendToAssistantHTTP(t *testing.T) {
	eng, devH, tok, held := setupAssistantHTTP(t, true)
	const ip = "10.42.0.55:1234"
	id := ringCall(t, eng, "trunk-h1")
	path := assistantPath(id)

	if rec := doReq(devH, http.MethodGet, path, ip, tok[0], nil); rec.Code != http.StatusMethodNotAllowed ||
		!strings.Contains(rec.Header().Get("Allow"), http.MethodPost) {
		t.Fatalf("GET: %d %v", rec.Code, rec.Header())
	}
	if rec := doReq(devH, http.MethodPost, path, ip, "", `{}`); rec.Code != http.StatusUnauthorized {
		t.Fatalf("no token: %d", rec.Code)
	}
	for _, c := range []struct {
		body  string
		code  int
		ecode contract.ErrorCode
		field string
	}{
		{"", 400, contract.ErrBadRequest, ""},
		{`[]`, 400, contract.ErrBadRequest, ""},
		{`{"first_name": 5}`, 400, contract.ErrBadRequest, ""},
		{`{"name": "Jan"}`, 400, contract.ErrBadRequest, ""},
		{`{"first_name": "Jan"} {}`, 400, contract.ErrBadRequest, ""},
		{`{"first_name": "Jan\nde Vries"}`, 422, contract.ErrInvalidField, "first_name"},
		{`{"first_name": "Jan\u0007"}`, 422, contract.ErrInvalidField, "first_name"},
		{`{"first_name": "` + strings.Repeat("a", 41) + `"}`, 422, contract.ErrInvalidField, "first_name"},
	} {
		rec := doReq(devH, http.MethodPost, path, ip, tok[0], c.body)
		eb := errorBody(t, rec.Body.Bytes())
		if rec.Code != c.code || eb.Code != c.ecode || eb.Field != c.field || strings.Contains(eb.Message, "Jan") {
			t.Errorf("%q: %d %s", c.body, rec.Code, rec.Body.String())
		}
	}
	for _, p := range []string{assistantPath(contract.NewCallID()), assistantPath("not-a-call")} {
		if rec := doReq(devH, http.MethodPost, p, ip, tok[0], `{}`); rec.Code != http.StatusNotFound {
			t.Errorf("%s: %d %s", p, rec.Code, rec.Body.String())
		}
	}
	if v := eng.Settings(); !v.Receptionist.Available {
		t.Fatal("receptionist.available false with an assistant")
	}

	// The fixture's body.
	fixture, err := os.ReadFile(filepath.Join("..", "..", "api", "fixtures", "assistant_request.json"))
	if err != nil {
		t.Fatal(err)
	}
	rec := doReq(devH, http.MethodPost, path, ip, tok[0], string(fixture))
	if rec.Code != http.StatusOK {
		t.Fatalf("send: %d %s", rec.Code, rec.Body.String())
	}
	var resp contract.AssistantResponse
	if err := json.Unmarshal(rec.Body.Bytes(), &resp); err != nil || resp.Call.Validate() != nil ||
		resp.Call.State != contract.StateRinging || resp.Call.Device != contract.DeviceAssistant || resp.Call.CallID != id {
		t.Fatalf("send answer %s %v", rec.Body.String(), err)
	}
	if strings.Contains(rec.Body.String(), "Jan") {
		t.Fatalf("the answer echoes the name: %s", rec.Body.String())
	}
	if cc := <-held.calls; cc.ContactName != "Jan" || !cc.SentByOwner {
		t.Fatalf("prompt context %+v", cc)
	}

	// Repeats from either phone, with any body, change nothing.
	for _, c := range []struct{ tok, body string }{{tok[0], `{}`}, {tok[1], `{"first_name": null}`}, {tok[1], `{"first_name": "  ` + strings.Repeat("b", 40) + ` "}`}} {
		rec := doReq(devH, http.MethodPost, path, ip, c.tok, c.body)
		var again contract.AssistantResponse
		if rec.Code != http.StatusOK || json.Unmarshal(rec.Body.Bytes(), &again) != nil || again.Call.Version != resp.Call.Version ||
			again.Call.Device != contract.DeviceAssistant {
			t.Fatalf("repeat %q: %d %s", c.body, rec.Code, rec.Body.String())
		}
	}
	for _, action := range []string{"answer", "decline"} {
		p := strings.Replace(contract.PathCallAnswer, "{call_id}", string(id), 1)
		if action == "decline" {
			p = strings.Replace(contract.PathCallDecline, "{call_id}", string(id), 1)
		}
		rec := doReq(devH, http.MethodPost, p, ip, tok[1], nil)
		if eb := errorBody(t, rec.Body.Bytes()); rec.Code != http.StatusConflict || eb.Code != contract.ErrInvalidCallState {
			t.Errorf("%s while connecting: %d %s", action, rec.Code, rec.Body.String())
		}
	}
}

// TestSendToAssistantHTTPUnavailable: without an OpenAI key the answer is
// the 503 of the fixture, the call keeps ringing, and GET /v1/settings
// says receptionist.available false.
func TestSendToAssistantHTTPUnavailable(t *testing.T) {
	eng, devH, tok, _ := setupAssistantHTTP(t, false)
	const ip = "10.42.0.55:1234"
	id := ringCall(t, eng, "trunk-u1")
	rec := doReq(devH, http.MethodPost, assistantPath(id), ip, tok[0], `{"first_name": "Jan"}`)
	want, err := os.ReadFile(filepath.Join("..", "..", "api", "fixtures", "error_assistant_unavailable.json"))
	if err != nil {
		t.Fatal(err)
	}
	var got, exp any
	_ = json.Unmarshal(rec.Body.Bytes(), &got)
	_ = json.Unmarshal(want, &exp)
	if rec.Code != http.StatusServiceUnavailable || !sameJSON(got, exp) {
		t.Fatalf("no assistant: %d %s", rec.Code, rec.Body.String())
	}
	rec = doReq(devH, http.MethodGet, strings.Replace(contract.PathCall, "{call_id}", string(id), 1), ip, tok[0], nil)
	var v contract.CallView
	if json.Unmarshal(rec.Body.Bytes(), &v) != nil || v.State != contract.StateRinging || v.Device != contract.DeviceRinging {
		t.Fatalf("after 503: %s", rec.Body.String())
	}
	rec = doReq(devH, http.MethodGet, contract.PathSettings, ip, tok[0], nil)
	var s contract.SettingsResponse
	if rec.Code != http.StatusOK || json.Unmarshal(rec.Body.Bytes(), &s) != nil || s.Receptionist.Available ||
		!strings.Contains(rec.Body.String(), `"available":false`) {
		t.Fatalf("settings: %d %s", rec.Code, rec.Body.String())
	}
}

// TestSettingsAvailableHTTP: GET and PATCH /v1/settings say
// receptionist.available true with an assistant, and a PATCH that sends
// it is 400 (read-only).
func TestSettingsAvailableHTTP(t *testing.T) {
	_, devH, tok, _ := setupAssistantHTTP(t, true)
	const ip = "10.42.0.55:1234"
	rec := doReq(devH, http.MethodGet, contract.PathSettings, ip, tok[0], nil)
	if rec.Code != http.StatusOK || !strings.Contains(rec.Body.String(), `"available":true`) {
		t.Fatalf("GET: %d %s", rec.Code, rec.Body.String())
	}
	rec = doReq(devH, http.MethodPatch, contract.PathSettings, ip, tok[0], `{"version":0,"receptionist":{"enabled":true}}`)
	if rec.Code != http.StatusOK || !strings.Contains(rec.Body.String(), `"available":true`) {
		t.Fatalf("PATCH: %d %s", rec.Code, rec.Body.String())
	}
	rec = doReq(devH, http.MethodPatch, contract.PathSettings, ip, tok[0], `{"version":1,"receptionist":{"available":false}}`)
	if rec.Code != http.StatusBadRequest {
		t.Fatalf("PATCH available: %d %s", rec.Code, rec.Body.String())
	}
}
