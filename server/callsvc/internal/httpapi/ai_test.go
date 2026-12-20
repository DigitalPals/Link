package httpapi

import (
	"encoding/json"
	"github.com/DigitalPals/link/server/callsvc/contract"
	"net/http"
	"testing"
)

func TestAIStatusAndPreferences(t *testing.T) {
	env := newHistoryEnv(t, nil)
	tok := env.enroll("iPhone Duo", contract.PlatformIOS, true).Credentials.APIToken
	for _, tc := range []struct {
		method, token string
		status        int
	}{{"GET", "", 401}, {"POST", tok, 405}, {"GET", tok, 200}} {
		rec := doReq(env.devH, tc.method, contract.PathAIStatus, lanAddr, tc.token, nil)
		if rec.Code != tc.status {
			t.Fatalf("status %d", rec.Code)
		}
		if tc.status == http.StatusOK {
			var s contract.AIStatus
			if json.Unmarshal(rec.Body.Bytes(), &s) != nil || s.Month == "" || s.Issues == nil {
				t.Fatalf("invalid response %v", s)
			}
		}
	}
	got := env.patchSettings(tok, `{"version":0,"ai":{"favourites_break_quiet":true,"retention_days":7}}`)
	if !got.AI.FavouritesBreakQuiet || got.AI.RetentionDays != 7 || got.Version != 1 {
		t.Fatal("patch failed")
	}
	if env.patchSettingsRaw(tok, `{"version":0,"ai":{"retention_days":30}}`).code != 409 {
		t.Fatal("stale edit accepted")
	}
	if env.patchSettingsRaw(tok, `{"version":1,"ai":{"retention_days":2}}`).code != 422 {
		t.Fatal("bad retention accepted")
	}
}
