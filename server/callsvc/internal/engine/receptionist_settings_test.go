package engine

import (
	"reflect"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

func receptionistPatch(version int64, enabled *bool, after *int, quiet *bool) contract.PatchSettingsRequest {
	return contract.PatchSettingsRequest{Version: &version,
		Receptionist: &contract.ReceptionistPatch{Enabled: enabled, AnswerAfterS: after, DuringQuietHours: quiet}}
}

// TestPatchReceptionist walks the receptionist group through PATCH
// /v1/settings: the rules of the other groups (refusals change nothing, a
// change bumps the version, reaches every stream and notifies the other
// phones, a request that changes nothing sends nothing), its own notices,
// and a restart keeps it.
func TestPatchReceptionist(t *testing.T) {
	clock := &fakeClock{t: time.Date(2026, 12, 14, 12, 0, 0, 0, time.UTC)}
	dir := t.TempDir()
	env := newLineEnv(t, dir, nil, clock)
	iosAlert, iosOld, android := env.enrollPhones(t)
	streams := subscribeAll(t, env.eng, iosAlert, iosOld, android)
	e := env.eng

	if got := e.Settings().Receptionist.Stored(); got != contract.DefaultReceptionist() {
		t.Fatalf("a new server: %+v", got)
	}
	notices := func(step string, want ...contract.ServerChange) {
		t.Helper()
		e.PushWait()
		var got []contract.ServerChange
		for _, p := range env.serverPushes()[iosAlert] {
			got = append(got, p.msg.ServerChange)
		}
		if !slices.Equal(sorted(changeNames(got)), sorted(changeNames(want))) {
			t.Fatalf("%s: the iPhone was told %v, want %v", step, got, want)
		}
		if n := len(env.serverPushes()[android]); n != 0 {
			t.Fatalf("%s: the phone that made the changes was told %d times", step, n)
		}
	}

	for _, c := range []struct {
		about string
		req   contract.PatchSettingsRequest
		field string
	}{
		{"an empty receptionist", receptionistPatch(0, nil, nil, nil), "receptionist"},
		{"a delay below 10", receptionistPatch(0, ptr(true), ptr(9), nil), "receptionist.answer_after_s"},
		{"a delay above 20", receptionistPatch(0, nil, ptr(21), nil), "receptionist.answer_after_s"},
	} {
		resp, apiErr := e.PatchSettings(android, c.req)
		if apiErr == nil || apiErr.Code != contract.ErrInvalidField || apiErr.Field != c.field || apiErr.Message == "" {
			t.Fatalf("%s: %+v %+v, want invalid_field on %q", c.about, resp, apiErr, c.field)
		}
		if got := e.Settings(); got.Version != 0 || got.Receptionist.Stored() != contract.DefaultReceptionist() {
			t.Fatalf("%s changed the settings: %+v", c.about, got)
		}
		streams.expect(t, c.about)
		notices(c.about)
	}

	// A new delay while off: an event, no notice.
	if resp, apiErr := e.PatchSettings(android, receptionistPatch(0, nil, ptr(12), nil)); apiErr != nil || resp.Version != 1 ||
		resp.Receptionist.Stored() != (contract.Receptionist{AnswerAfterS: 12, DuringQuietHours: true, Voice: contract.DefaultReceptionistVoice,
			SpamToAssistant: true}) || resp.Validate() != nil {
		t.Fatalf("delay while off: %+v %v", resp, apiErr)
	}
	streams.expect(t, "delay while off", 1)
	notices("delay while off")

	// On: receptionist_on; the same again changes nothing.
	if resp, apiErr := e.PatchSettings(android, receptionistPatch(1, ptr(true), nil, nil)); apiErr != nil || resp.Version != 2 ||
		!resp.Receptionist.Enabled || !reflect.DeepEqual(resp, e.Settings()) {
		t.Fatalf("on: %+v %v", resp, apiErr)
	}
	streams.expect(t, "on", 2)
	notices("on", contract.ServerChangeReceptionistOn)
	if resp, apiErr := e.PatchSettings(android, receptionistPatch(2, ptr(true), ptr(12), ptr(true))); apiErr != nil || resp.Version != 2 {
		t.Fatalf("no change: %+v %v", resp, apiErr)
	}
	streams.expect(t, "no change")
	notices("no change", contract.ServerChangeReceptionistOn)

	// Not during quiet hours while on: receptionist_on again.
	clock.Add(time.Second)
	if resp, apiErr := e.PatchSettings(android, receptionistPatch(2, nil, nil, ptr(false))); apiErr != nil || resp.Version != 3 ||
		resp.Receptionist.Stored() != (contract.Receptionist{Enabled: true, AnswerAfterS: 12, Voice: contract.DefaultReceptionistVoice,
			SpamToAssistant: true}) {
		t.Fatalf("quiet hours choice: %+v %v", resp, apiErr)
	}
	streams.expect(t, "quiet hours choice", 3)
	notices("quiet hours choice", contract.ServerChangeReceptionistOn, contract.ServerChangeReceptionistOn)

	// Off: receptionist_off; the delay is kept.
	clock.Add(time.Second)
	if resp, apiErr := e.PatchSettings(android, receptionistPatch(3, ptr(false), nil, nil)); apiErr != nil || resp.Version != 4 ||
		resp.Receptionist.Stored() != (contract.Receptionist{AnswerAfterS: 12, Voice: contract.DefaultReceptionistVoice, SpamToAssistant: true}) {
		t.Fatalf("off: %+v %v", resp, apiErr)
	}
	streams.expect(t, "off", 4)
	notices("off", contract.ServerChangeReceptionistOn, contract.ServerChangeReceptionistOn, contract.ServerChangeReceptionistOff)

	// It survives a restart.
	e.Close()
	env2 := newLineEnv(t, dir, nil, clock)
	if got := env2.eng.Settings(); got.Version != 4 ||
		got.Receptionist.Stored() != (contract.Receptionist{AnswerAfterS: 12, Voice: contract.DefaultReceptionistVoice, SpamToAssistant: true}) {
		t.Fatalf("after restart: %+v", got)
	}
	if logs := env.logs.String(); !strings.Contains(logs, `"server_change":"receptionist_off"`) ||
		!strings.Contains(logs, `"receptionist_answer_after_s":12`) {
		t.Fatalf("logs:\n%s", logs)
	}
}
