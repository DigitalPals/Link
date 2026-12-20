package httpapi

import (
	"encoding/json"
	"fmt"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/engine"
)

func (env *historyEnv) post(path, token string, body any) *httpResult {
	rec := doReq(env.devH, http.MethodPost, path, lanAddr, token, body)
	return &httpResult{code: rec.Code, body: rec.Body.Bytes()}
}

func deletedEventOn(t *testing.T, ch <-chan engine.SSEEvent) contract.DeletedEvent {
	t.Helper()
	for {
		select {
		case ev := <-ch:
			if ev.Type != contract.EventDeleted {
				continue
			}
			var d contract.DeletedEvent
			if err := json.Unmarshal(ev.Data, &d); err != nil {
				t.Fatal(err)
			}
			return d
		case <-time.After(time.Second):
			t.Fatal("no deleted event")
		}
	}
}

func historyIDs(entries []contract.HistoryEntry) map[contract.CallID]bool {
	out := map[contract.CallID]bool{}
	for _, e := range entries {
		out[e.CallID] = true
	}
	return out
}

// TestHistoryDelete: a delete from one phone removes the entries for both,
// tells both streams, is idempotent, survives a restart and is not undone by
// the start-up backfill from call records.
func TestHistoryDelete(t *testing.T) {
	env := newHistoryEnv(t, nil)
	ios := env.enroll("iPhone Duo", contract.PlatformIOS, true)
	fold := env.enroll("Galaxy Z Fold8", contract.PlatformAndroid, true)
	iosID, foldID := ios.Device.DeviceID, fold.Device.DeviceID

	// A folded row: two missed calls from Anna; then one from Bob.
	anna1 := env.missedCall("+31612345678", iosID)
	env.clock.Advance(time.Minute)
	anna2 := env.missedCall("+31612345678", iosID)
	env.clock.Advance(time.Minute)
	bob := env.missedCall("+31687654321", iosID)

	iosCh, unsubIOS := env.eng.SSE().Subscribe(iosID)
	defer unsubIOS()
	foldCh, unsubFold := env.eng.SSE().Subscribe(foldID)
	defer unsubFold()

	// The Fold deletes Anna's row (an unknown id and a duplicate ride along).
	body := contract.HistoryDeleteRequest{CallIDs: []contract.CallID{anna2, anna1, contract.NewCallID(), anna1}}
	if res := env.post(contract.PathHistoryDelete, fold.Credentials.APIToken, body); res.code != http.StatusNoContent || len(res.body) != 0 {
		t.Fatalf("delete: %d %s", res.code, res.body)
	}
	for name, ch := range map[string]<-chan engine.SSEEvent{"iPhone": iosCh, "Fold": foldCh} {
		d := deletedEventOn(t, ch)
		if d.Kind != contract.DeletedHistory || len(d.IDs) != 2 || d.IDs[0] != string(anna2) || d.IDs[1] != string(anna1) {
			t.Fatalf("%s: event %+v", name, d)
		}
	}
	for _, tok := range []string{ios.Credentials.APIToken, fold.Credentials.APIToken} {
		got := historyIDs(env.history(tok, "").Entries)
		if len(got) != 1 || !got[bob] {
			t.Fatalf("history after the delete: %v", got)
		}
	}
	// Again: 204, nothing to tell.
	if res := env.post(contract.PathHistoryDelete, ios.Credentials.APIToken, body); res.code != http.StatusNoContent {
		t.Fatalf("repeat: %d %s", res.code, res.body)
	}
	select {
	case ev := <-iosCh:
		t.Fatalf("event after a delete that removed nothing: %s %s", ev.Type, ev.Data)
	default:
	}

	// The call records are still there (24 h), so a restart would write
	// their entries again from them; the delete holds.
	if rec := doReq(env.devH, http.MethodGet, contract.CallPath(contract.PathCall, anna1), lanAddr, ios.Credentials.APIToken, nil); rec.Code != http.StatusOK {
		t.Fatalf("call record: %d", rec.Code)
	}
	env.restart()
	if got := historyIDs(env.history(ios.Credentials.APIToken, "").Entries); len(got) != 1 || !got[bob] {
		t.Fatalf("history after a restart: %v", got)
	}
	// Once the call records are pruned there is nothing left to remember.
	env.clock.Advance(contract.EndedCallRetention + time.Hour)
	env.restart()
	if got := historyIDs(env.history(ios.Credentials.APIToken, "").Entries); len(got) != 1 || !got[bob] {
		t.Fatalf("history after the call records went: %v", got)
	}
	if st := env.stateFile(); strings.Contains(st, string(anna1)) || strings.Contains(st, "deleted_history") {
		t.Fatal("a deleted call id is still in the state file after its call record went")
	}

	// No number in the log.
	for _, n := range []string{"612345678", "687654321"} {
		if strings.Contains(env.logs.String(), n) {
			t.Fatalf("log contains %q", n)
		}
	}
}

// TestDeleteEndpointsRequestRules: auth, method, body checks and caps for
// both delete calls.
func TestDeleteEndpointsRequestRules(t *testing.T) {
	env := newHistoryEnv(t, nil)
	ios := env.enroll("iPhone Duo", contract.PlatformIOS, true)
	tok := ios.Credentials.APIToken
	id := string(contract.NewCallID())

	for _, path := range []string{contract.PathHistoryDelete, contract.PathSMSDelete} {
		if res := env.post(path, "", `{}`); res.code != http.StatusUnauthorized {
			t.Errorf("%s without a token: %d", path, res.code)
		}
		if rec := doReq(env.devH, http.MethodPost, path, "203.0.113.5:1", tok, `{}`); rec.Code != http.StatusForbidden {
			t.Errorf("%s from outside: %d", path, rec.Code)
		}
		for _, m := range []string{http.MethodGet, http.MethodDelete, http.MethodPut} {
			if rec := doReq(env.devH, m, path, lanAddr, tok, nil); rec.Code != http.StatusMethodNotAllowed {
				t.Errorf("%s %s: %d", m, path, rec.Code)
			}
		}
	}

	ids := func(n int) string {
		parts := make([]string, n)
		for i := range parts {
			parts[i] = `"` + string(contract.NewMessageID()) + `"`
		}
		return "[" + strings.Join(parts, ",") + "]"
	}
	cases := []struct {
		path, body string
		status     int
		code       contract.ErrorCode
		field      string
	}{
		{contract.PathHistoryDelete, `{"call_ids":["` + id + `"]}`, 204, "", ""},
		{contract.PathHistoryDelete, `{"call_ids":` + ids(200) + `}`, 204, "", ""},
		{contract.PathHistoryDelete, `{"call_ids":` + ids(201) + `}`, 422, contract.ErrInvalidField, "call_ids"},
		{contract.PathHistoryDelete, `{"call_ids":[]}`, 422, contract.ErrInvalidField, "call_ids"},
		{contract.PathHistoryDelete, `{}`, 422, contract.ErrInvalidField, "call_ids"},
		{contract.PathHistoryDelete, `{"call_ids":["` + strings.ToUpper(id) + `"]}`, 422, contract.ErrInvalidField, "call_ids"},
		{contract.PathHistoryDelete, `{"call_ids":"` + id + `"}`, 400, contract.ErrBadRequest, ""},
		{contract.PathHistoryDelete, `{"call_ids":["` + id + `"],"all":true}`, 400, contract.ErrBadRequest, ""},
		{contract.PathHistoryDelete, `null`, 400, contract.ErrBadRequest, ""},
		{contract.PathSMSDelete, `{"message_ids":` + ids(500) + `}`, 204, "", ""},
		{contract.PathSMSDelete, `{"peer":"+31612345678"}`, 204, "", ""},
		{contract.PathSMSDelete, `{"message_ids":` + ids(501) + `}`, 422, contract.ErrInvalidField, "message_ids"},
		{contract.PathSMSDelete, `{}`, 422, contract.ErrInvalidField, "message_ids"},
		{contract.PathSMSDelete, `{"message_ids":["` + id + `"],"peer":"+31612345678"}`, 422, contract.ErrInvalidField, "message_ids"},
		{contract.PathSMSDelete, `{"message_ids":[]}`, 422, contract.ErrInvalidField, "message_ids"},
		{contract.PathSMSDelete, `{"peer":" "}`, 422, contract.ErrInvalidField, "peer"},
		{contract.PathSMSDelete, `{"peer":42}`, 400, contract.ErrBadRequest, ""},
		{contract.PathSMSDelete, `{"message_ids":` + ids(500) + `,"x":"` + strings.Repeat("a", contract.MaxDeleteRequestBodyBytes) + `"}`, 413, contract.ErrPayloadTooLarge, ""},
	}
	for i, c := range cases {
		res := env.post(c.path, tok, c.body)
		if res.code != c.status {
			t.Errorf("case %d (%s): %d %s, want %d", i, c.path, res.code, res.body, c.status)
			continue
		}
		if c.status == http.StatusNoContent {
			continue
		}
		if eb := errorOf(t, res); eb.Code != c.code || eb.Field != c.field {
			t.Errorf("case %d (%s): %+v, want %s field %q", i, c.path, eb, c.code, c.field)
		}
	}

	// The other routes keep their 8 KiB cap.
	big := fmt.Sprintf(`{"favourites":[],"version":0,"x":"%s"}`, strings.Repeat("a", contract.MaxRequestBodyBytes))
	if rec := doReq(env.devH, http.MethodPut, contract.PathFavourites, lanAddr, tok, big); rec.Code != http.StatusRequestEntityTooLarge {
		t.Errorf("8 KiB cap: %d", rec.Code)
	}
}

func (env *historyEnv) stateFile() string {
	env.t.Helper()
	b, err := os.ReadFile(filepath.Join(env.dir, "state", "state.json"))
	if err != nil {
		env.t.Fatal(err)
	}
	return string(b)
}
