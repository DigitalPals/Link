package httpapi

import (
	"encoding/json"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

func TestRingReportsArePerOfferAndOnlyInAdminMemory(t *testing.T) {
	env := newHistoryEnv(t, nil)
	a := env.enroll("Android", contract.PlatformAndroid, true)
	i := env.enroll("iPhone", contract.PlatformIOS, true)
	id, trunk := env.ring("+31612345678", a.Device.DeviceID)
	late := env.enroll("New", contract.PlatformAndroid, true)
	raw, err := os.ReadFile("../../api/fixtures/ring_report.json")
	if err != nil {
		t.Fatal(err)
	}
	valid := string(raw)
	path := contract.CallPath(contract.PathCallRingReport, id)
	post := func(token, body string, want int) {
		t.Helper()
		rec := doReq(env.devH, "POST", path, lanAddr, token, body)
		if rec.Code != want || strings.Contains(rec.Body.String(), "private") || strings.Contains(env.logs.String(), "private") {
			t.Fatalf("ring status %d, want %d", rec.Code, want)
		}
	}
	tok := a.Credentials.APIToken
	post("", valid, 401)
	post(late.Credentials.APIToken, valid, 404)
	post(tok, strings.Replace(valid, "{", `{"private":1,`, 1), 400)
	post(tok, strings.Replace(valid, `"ring": 1`, `"ring": 2`, 1), 404)
	priority := strings.Replace(valid, "{", `{"push_priority":"normal",`, 1)
	notification := strings.Replace(valid, "received", "notification_failed", 1)
	for _, bad := range []string{
		"{}",
		strings.Replace(valid, "received", "private", 1),
		strings.Replace(valid, "push", "private", 1),
		strings.Replace(valid, "received", "callkit_shown", 1),
		strings.Replace(valid, `"elapsed_ms": 0`, `"elapsed_ms": null`, 1),
		strings.Replace(valid, `"elapsed_ms": 0`, `"elapsed_ms": -1`, 1),
		strings.Replace(priority, "normal", "private", 1),
		strings.Replace(priority, `"push"`, `"view"`, 1),
		strings.Replace(notification, "{", `{"sound_state":"private",`, 1),
	} {
		post(tok, bad, 422)
	}
	post(i.Credentials.APIToken, priority, 422)
	post(tok, strings.Replace(notification, "{", `{"sound_state":"dnd",`, 1), 204)
	post(tok, strings.Replace(valid, "received", "notification_accepted", 1), 204)
	post(tok, priority, 204)

	post(tok, valid, 204)
	view := doReq(env.devH, "GET", "/v1/calls/"+string(id), lanAddr, tok, nil)
	if view.Code != 200 || strings.Contains(view.Body.String(), "reports") || strings.Contains(view.Body.String(), "ring_attempts") {
		t.Fatal("diagnostics leaked to a phone")
	}
	env.channelGone(trunk)
	post(i.Credentials.APIToken, strings.Replace(valid, "received", "callkit_dnd", 1), 204)
	rec := doReq(env.admH, "GET", contract.PathAdminCalls, lanAddr, "", nil)
	var calls contract.AdminCallsResponse
	if rec.Code != 200 || json.Unmarshal(rec.Body.Bytes(), &calls) != nil || len(calls.Calls) != 1 || len(calls.Calls[0].RingAttempts) != 2 {
		t.Fatalf("admin calls %d", rec.Code)
	}
	for _, offer := range calls.Calls[0].RingAttempts {
		if offer.Ring != 1 || offer.OfferedAtMS <= 0 {
			t.Fatal("missing offer")
		}
		if offer.DeviceID == a.Device.DeviceID {
			if len(offer.Reports) != 2 || offer.Reports[0].Event != "notification_failed" || offer.Reports[1].Event != "received" ||
				offer.Reports[0].SoundState != "dnd" || offer.Reports[1].PushPriority != "normal" {
				t.Fatal("duplicate or misattributed Android reports")
			}
		} else if offer.DeviceID != i.Device.DeviceID || len(offer.Reports) != 1 || offer.Reports[0].Event != "callkit_dnd" {
			t.Fatal("wrong iPhone report")
		}
	}
	env.clock.Advance(6 * time.Minute)
	post(tok, valid, 404)
	env.restart()
	if len(env.eng.AdminListCalls().Calls[0].RingAttempts) != 0 {
		t.Fatal("persisted diagnostics")
	}
}
