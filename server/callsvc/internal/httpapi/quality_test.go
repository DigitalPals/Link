package httpapi

import (
	"encoding/json"
	"net/http"
	"os"
	"strings"
	"testing"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/engine"
	"github.com/DigitalPals/link/server/callsvc/internal/gateway"
)

func TestDeviceQualityAndHealth(t *testing.T) {
	env := newHistoryEnv(t, nil)
	var delivered bool
	env.configure = func(c *engine.Config) {
		c.OnCallTiming = func(gateway.LinkCallTiming) {}
		c.OnHandsetQuality = func(_ *gateway.QualityRef, p contract.Platform, q contract.CallQuality) {
			delivered = p == contract.PlatformIOS && *q.LostPackets == 5
		}
	}
	env.restart()
	health := func(want string) {
		rec := doReq(env.devH, "GET", contract.PathHealth, lanAddr, "", nil)
		var body map[string]string
		if rec.Code != 200 || json.Unmarshal(rec.Body.Bytes(), &body) != nil || body["status"] != want || len(body) != 2 {
			t.Fatalf("health: %s", rec.Body)
		}
	}
	health("degraded")
	owner := env.enroll("owner", contract.PlatformIOS, true)
	other := env.enroll("other", contract.PlatformAndroid, true)
	health("ok")
	id := env.answeredCall("+31612345678", owner.Device.DeviceID)
	path := "/v1/calls/" + string(id) + "/quality"
	raw, err := os.ReadFile("../../api/fixtures/call_quality.json")
	if err != nil {
		t.Fatal(err)
	}
	valid := string(raw)
	post := func(token, body string, want int) {
		rec := doReq(env.devH, http.MethodPost, path, lanAddr, token, body)
		if rec.Code != want || strings.Contains(rec.Body.String(), "private") || strings.Contains(env.logs.String(), "private") {
			t.Fatalf("quality status %d, want %d", rec.Code, want)
		}
	}
	token := owner.Credentials.APIToken
	post("", valid, 401)
	post(other.Credentials.APIToken, valid, 404)
	post(token, strings.Replace(valid, "{", `{"private":1,`, 1), 400)
	for _, bad := range []string{"{}", strings.Replace(valid, "opus", "private", 1), strings.Replace(valid, "normal", "private", 1), strings.Replace(valid, `"rx_loss_pct": 3`, `"rx_loss_pct": 101`, 1), strings.Replace(valid, `"rtt_ms": 42`, `"rtt_ms": null`, 1)} {
		post(token, bad, 422)
	}
	if delivered {
		t.Fatal("accepted invalid report")
	}
	post(token, valid, 204)
	if !delivered {
		t.Fatal("missing summary")
	}
	env.restart()
	post(token, valid, 404)
}
