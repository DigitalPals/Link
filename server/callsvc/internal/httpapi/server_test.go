package httpapi

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/apprelease"
	"github.com/DigitalPals/link/server/callsvc/internal/engine"
	"github.com/DigitalPals/link/server/callsvc/internal/voicepreview"
)

// strictInto decodes a 200 body with no unknown fields.
func strictInto(t *testing.T, step string, res *httpResult, v any) {
	t.Helper()
	if res.code != http.StatusOK && res.code != http.StatusAccepted && res.code != http.StatusCreated {
		t.Fatalf("%s: %d %s", step, res.code, res.body)
	}
	dec := json.NewDecoder(bytes.NewReader(res.body))
	dec.DisallowUnknownFields()
	if err := dec.Decode(v); err != nil {
		t.Fatalf("%s: %v in %s", step, err, res.body)
	}
}

func TestActivityEndpoint(t *testing.T) {
	env := newHistoryEnv(t, nil)
	fold := env.enroll("Galaxy Z Fold8", contract.PlatformAndroid, false)
	token := fold.Credentials.APIToken
	cur := env.settings(token)
	toggled, want := "true", contract.ActivityTranscriptsOn
	if cur.Transcripts.Enabled {
		toggled, want = "false", contract.ActivityTranscriptsOff
	}
	env.patchSettings(token, `{"version":`+jsonInt(cur.Version)+`,"transcripts":{"enabled":`+toggled+`}}`)

	var page contract.ActivityResponse
	strictInto(t, "first page", call(env.devH, http.MethodGet, contract.PathActivity, lanAddr, token, nil), &page)
	if fe := page.Validate(); fe != nil {
		t.Fatalf("page invalid: %v", fe)
	}
	var kinds []contract.ActivityKind
	for _, ev := range page.Events {
		kinds = append(kinds, ev.Kind)
	}
	if len(kinds) != 3 || kinds[0] != want || kinds[1] != contract.ActivityPhoneAdded ||
		kinds[2] != contract.ActivityServerStarted || page.More {
		t.Fatalf("kinds %v more %v", kinds, page.More)
	}
	if page.Events[0].By != "Galaxy Z Fold8" {
		t.Errorf("by %q", page.Events[0].By)
	}

	// Paging.
	var one contract.ActivityResponse
	strictInto(t, "limit", call(env.devH, http.MethodGet, contract.PathActivity+"?limit=1", lanAddr, token, nil), &one)
	if len(one.Events) != 1 || !one.More || one.Events[0].ID != page.Events[0].ID {
		t.Fatalf("limit=1: %+v", one)
	}
	var rest contract.ActivityResponse
	strictInto(t, "before", call(env.devH, http.MethodGet, contract.PathActivity+"?before="+one.Events[0].ID, lanAddr, token, nil), &rest)
	if len(rest.Events) != 2 || rest.More || rest.Events[0].ID != page.Events[1].ID {
		t.Fatalf("before: %+v", rest)
	}

	expectError(t, "bad limit", call(env.devH, http.MethodGet, contract.PathActivity+"?limit=0", lanAddr, token, nil), contract.ErrInvalidField, "limit")
	expectError(t, "bad before", call(env.devH, http.MethodGet, contract.PathActivity+"?before=x", lanAddr, token, nil), contract.ErrInvalidField, "before")
	expectError(t, "unknown parameter", call(env.devH, http.MethodGet, contract.PathActivity+"?cursor=1", lanAddr, token, nil), contract.ErrBadRequest, "")
	expectError(t, "no token", call(env.devH, http.MethodGet, contract.PathActivity, lanAddr, "", nil), contract.ErrUnauthorized, "")
	expectError(t, "post", call(env.devH, http.MethodPost, contract.PathActivity, lanAddr, token, nil), contract.ErrMethodNotAllowed, "")
}

func TestReleasesEndpoint(t *testing.T) {
	env := newHistoryEnv(t, nil)
	token := env.enroll("Galaxy Z Fold8", contract.PlatformAndroid, false).Credentials.APIToken
	state := filepath.Join(env.dir, "state")
	android, gateway := apprelease.New(state), apprelease.NewGateway(state)

	// Without the stores, and with nothing published: both null.
	bare := call(env.devH, http.MethodGet, contract.PathReleases, lanAddr, token, nil)
	h, err := NewDeviceHandler(env.eng, WithAndroidReleases(android), WithGatewayReleases(gateway))
	if err != nil {
		t.Fatal(err)
	}
	empty := call(h, http.MethodGet, contract.PathReleases, lanAddr, token, nil)
	for _, res := range []*httpResult{bare, empty} {
		if res.code != http.StatusOK || string(bytes.TrimSpace(res.body)) != `{"android":null,"gateway":null}` {
			t.Fatalf("nothing published: %d %s", res.code, res.body)
		}
	}

	when := time.Date(2026, 12, 10, 21, 4, 5, 0, time.UTC)
	for _, p := range []struct {
		store *apprelease.Store
		code  int
		name  string
	}{{android, 3, "0.3.0"}, {gateway, 16, "0.12.0"}} {
		apk := filepath.Join(t.TempDir(), "app.apk")
		if err := os.WriteFile(apk, []byte("PK\x03\x04"+p.name), 0o600); err != nil {
			t.Fatal(err)
		}
		if _, err := p.store.Publish(apprelease.PublishRequest{APKPath: apk, VersionCode: p.code, VersionName: p.name, Now: when}); err != nil {
			t.Fatal(err)
		}
	}
	var got contract.ReleasesResponse
	strictInto(t, "published", call(h, http.MethodGet, contract.PathReleases, lanAddr, token, nil), &got)
	if fe := got.Validate(); fe != nil || got.Android == nil || got.Gateway == nil {
		t.Fatalf("releases %+v: %v", got, fe)
	}
	if *got.Android != (contract.Release{VersionName: "0.3.0", VersionCode: 3, PublishedAt: when, SizeBytes: 9}) ||
		*got.Gateway != (contract.Release{VersionName: "0.12.0", VersionCode: 16, PublishedAt: when, SizeBytes: 10}) {
		t.Errorf("releases %+v %+v", *got.Android, *got.Gateway)
	}

	// A damaged manifest is a server error, not a missing release.
	if err := os.WriteFile(filepath.Join(gateway.Dir(), "manifest.json"), []byte("{"), 0o600); err != nil {
		t.Fatal(err)
	}
	expectError(t, "damaged", call(h, http.MethodGet, contract.PathReleases, lanAddr, token, nil), contract.ErrInternal, "")
	expectError(t, "no token", call(h, http.MethodGet, contract.PathReleases, lanAddr, "", nil), contract.ErrUnauthorized, "")
}

func TestBackupsEndpoints(t *testing.T) {
	env := newHistoryEnv(t, nil)
	token := env.enroll("Galaxy Z Fold8", contract.PlatformAndroid, false).Credentials.APIToken

	var none contract.BackupsResponse
	strictInto(t, "none", call(env.devH, http.MethodGet, contract.PathBackups, lanAddr, token, nil), &none)
	if none.Last != nil || none.Recent == nil || len(none.Recent) != 0 {
		t.Fatalf("no backups: %+v", none)
	}

	// The hook records through the admin socket.
	at := env.clock.Now().Add(-time.Hour)
	var b contract.Backup
	strictInto(t, "record ok", call(env.admH, http.MethodPost, contract.PathAdminBackups, "", "",
		contract.AdminRecordBackupRequest{At: &at, Outcome: contract.BackupOK, SizeBytes: 1 << 30, DurationS: 95}), &b)
	if !b.At.Equal(at) || b.Outcome != contract.BackupOK || b.SizeBytes != 1<<30 || b.DurationS != 95 {
		t.Errorf("recorded %+v", b)
	}
	strictInto(t, "record failed", call(env.admH, http.MethodPost, contract.PathAdminBackups, "", "", `{"outcome":"failed"}`), &b)
	expectError(t, "bad outcome", call(env.admH, http.MethodPost, contract.PathAdminBackups, "", "", `{"outcome":"maybe"}`), contract.ErrInvalidField, "")
	expectError(t, "unknown field", call(env.admH, http.MethodPost, contract.PathAdminBackups, "", "", `{"outcome":"ok","node":"example-node"}`), contract.ErrBadRequest, "")
	expectError(t, "get", call(env.admH, http.MethodGet, contract.PathAdminBackups, "", "", nil), contract.ErrMethodNotAllowed, "")

	var page contract.BackupsResponse
	strictInto(t, "two", call(env.devH, http.MethodGet, contract.PathBackups, lanAddr, token, nil), &page)
	if fe := page.Validate(); fe != nil || len(page.Recent) != 2 || page.Recent[0].Outcome != contract.BackupFailed ||
		page.Last == nil || !page.Last.At.Equal(at) {
		t.Fatalf("backups %+v: %v", page, fe)
	}
	var log contract.ActivityResponse
	strictInto(t, "activity", call(env.devH, http.MethodGet, contract.PathActivity+"?limit=2", lanAddr, token, nil), &log)
	if log.Events[0].Kind != contract.ActivityBackupFailed || log.Events[1].Kind != contract.ActivityBackupOK {
		t.Errorf("activity %+v", log.Events)
	}

	// Kept across a restart.
	env.restart()
	var again contract.BackupsResponse
	strictInto(t, "after restart", call(env.devH, http.MethodGet, contract.PathBackups, lanAddr, token, nil), &again)
	if len(again.Recent) != 2 || again.Last == nil {
		t.Errorf("after restart %+v", again)
	}
}

func TestServerRestartEndpoint(t *testing.T) {
	restarted := make(chan contract.RestartTarget, 2)
	env := &historyEnv{t: t, dir: t.TempDir(), clock: &testClock{t: time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)}, logs: &bytes.Buffer{},
		configure: func(c *engine.Config) {
			c.RestartCallService = func() { restarted <- contract.RestartCallService }
			c.RestartAsterisk = func(context.Context) error { restarted <- contract.RestartAsterisk; return nil }
			c.RestartDelay = time.Millisecond
		}}
	env.start(nil)
	token := env.enroll("Galaxy Z Fold8", contract.PlatformAndroid, false).Credentials.APIToken

	var resp contract.RestartResponse
	strictInto(t, "asterisk", call(env.devH, http.MethodPost, contract.PathServerRestart, lanAddr, token, `{"target":"asterisk"}`), &resp)
	if resp.Target != contract.RestartAsterisk || !resp.At.Equal(env.clock.Now()) {
		t.Errorf("answer %+v", resp)
	}
	select {
	case got := <-restarted:
		if got != contract.RestartAsterisk {
			t.Errorf("restarted %s", got)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("Asterisk was not restarted")
	}

	res := call(env.devH, http.MethodPost, contract.PathServerRestart, lanAddr, token, `{"target":"callsvc"}`)
	expectError(t, "too soon", res, contract.ErrRestartTooSoon, "")
	if eb := errorOf(t, res); eb.RetryAfterSeconds != 60 {
		t.Errorf("retry_after_s %d", eb.RetryAfterSeconds)
	}
	env.clock.Advance(contract.RestartMinInterval)
	strictInto(t, "callsvc", call(env.devH, http.MethodPost, contract.PathServerRestart, lanAddr, token, `{"target":"callsvc"}`), &resp)
	select {
	case got := <-restarted:
		if got != contract.RestartCallService {
			t.Errorf("restarted %s", got)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("the call service was not restarted")
	}

	expectError(t, "bad target", call(env.devH, http.MethodPost, contract.PathServerRestart, lanAddr, token, `{"target":"proxmox"}`), contract.ErrInvalidField, "target")
	expectError(t, "unknown field", call(env.devH, http.MethodPost, contract.PathServerRestart, lanAddr, token, `{"target":"callsvc","now":true}`), contract.ErrBadRequest, "")
	expectError(t, "get", call(env.devH, http.MethodGet, contract.PathServerRestart, lanAddr, token, nil), contract.ErrMethodNotAllowed, "")
	expectError(t, "no token", call(env.devH, http.MethodPost, contract.PathServerRestart, lanAddr, "", `{"target":"callsvc"}`), contract.ErrUnauthorized, "")
}

// fakePreviews stands in for voicepreview.Cache: no OpenAI.
type fakePreviews struct {
	wav []byte
	err error
}

func (f fakePreviews) Preview(context.Context, string) ([]byte, error) { return f.wav, f.err }

func TestAssistantVoicesEndpoints(t *testing.T) {
	env := newHistoryEnv(t, nil)
	token := env.enroll("Galaxy Z Fold8", contract.PlatformAndroid, false).Credentials.APIToken

	var voices contract.AssistantVoicesResponse
	strictInto(t, "voices", call(env.devH, http.MethodGet, contract.PathAssistantVoices, lanAddr, token, nil), &voices)
	if fe := voices.Validate(); fe != nil || len(voices.Voices) != len(contract.ReceptionistVoices) || voices.Voices[0] != contract.ReceptionistVoices[0] {
		t.Fatalf("voices %+v: %v", voices, fe)
	}

	preview := contract.VoicePath(contract.PathAssistantVoicePreview, contract.DefaultReceptionistVoice)
	// No OpenAI key: no previews.
	expectError(t, "no key", call(env.devH, http.MethodGet, preview, lanAddr, token, nil), contract.ErrAssistantUnavailable, "")

	wav := []byte("RIFF....WAVEfmt sample")
	for _, tc := range []struct {
		step    string
		p       fakePreviews
		path    string
		code    contract.ErrorCode
		retryS  int
		success bool
	}{
		{step: "sample", p: fakePreviews{wav: wav}, path: preview, success: true},
		{step: "unknown voice", p: fakePreviews{wav: wav}, path: contract.VoicePath(contract.PathAssistantVoicePreview, "nl-nl-gone-1"), code: contract.ErrNotFound},
		{step: "refused key", p: fakePreviews{err: voicepreview.ErrNoAssistant}, path: preview, code: contract.ErrAssistantUnavailable},
		{step: "openai down", p: fakePreviews{err: errors.New("down")}, path: preview, code: contract.ErrServiceUnavailable, retryS: voicePreviewRetryAfterS},
		{step: "no preview segment", p: fakePreviews{wav: wav}, path: contract.PathAssistantVoices + "/" + contract.DefaultReceptionistVoice, code: contract.ErrNotFound},
		{step: "extra segment", p: fakePreviews{wav: wav}, path: preview + "/more", code: contract.ErrNotFound},
		{step: "empty voice", p: fakePreviews{wav: wav}, path: contract.PathAssistantVoices + "//preview", code: contract.ErrNotFound},
	} {
		h, err := NewDeviceHandler(env.eng, WithVoicePreviews(tc.p))
		if err != nil {
			t.Fatal(err)
		}
		rec := doReq(h, http.MethodGet, tc.path, lanAddr, token, nil)
		if tc.success {
			if rec.Code != http.StatusOK || rec.Header().Get("Content-Type") != "audio/wav" || !bytes.Equal(rec.Body.Bytes(), wav) {
				t.Errorf("%s: %d %q", tc.step, rec.Code, rec.Header().Get("Content-Type"))
			}
			continue
		}
		res := &httpResult{code: rec.Code, body: rec.Body.Bytes()}
		expectError(t, tc.step, res, tc.code, "")
		if got := errorOf(t, res).RetryAfterSeconds; got != tc.retryS {
			t.Errorf("%s: retry_after_s %d", tc.step, got)
		}
	}
	h, _ := NewDeviceHandler(env.eng, WithVoicePreviews(fakePreviews{wav: wav}))
	expectError(t, "no token", call(h, http.MethodGet, preview, lanAddr, "", nil), contract.ErrUnauthorized, "")
	expectError(t, "post", call(h, http.MethodPost, preview, lanAddr, token, nil), contract.ErrMethodNotAllowed, "")
}
