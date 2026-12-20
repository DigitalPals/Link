package contract

import (
	"net/http"
	"testing"
)

func TestTransitionsAreExactlyTheDocumentedOnes(t *testing.T) {
	allowed := map[Direction]map[[2]CallState]bool{
		DirectionInbound: {
			{StateRinging, StateAnswering}:   true,
			{StateRinging, StateEnded}:       true,
			{StateAnswering, StateConnected}: true,
			{StateAnswering, StateEnded}:     true,
			{StateConnected, StateEnded}:     true,
			{StateRinging, StateAssistant}:   true,
			{StateAssistant, StateScreening}: true,
			{StateAssistant, StateAnswering}: true, // a phone picks up from the assistant
			{StateAssistant, StateEnded}:     true,
			{StateScreening, StateAnswering}: true,
			{StateScreening, StateEnded}:     true,
			{StateScreening, StateAssistant}: true, // back: no phone took the screened call
			{StateAnswering, StateAssistant}: true, // back: the put-through's or pickup's winner failed to join
		},
		DirectionOutbound: {
			{StatePending, StateDialing}:   true,
			{StatePending, StateEnded}:     true,
			{StateDialing, StateConnected}: true,
			{StateDialing, StateEnded}:     true,
			{StateConnected, StateEnded}:   true,
		},
	}
	for _, d := range AllDirections {
		for _, from := range AllCallStates {
			for _, to := range AllCallStates {
				want := allowed[d][[2]CallState{from, to}]
				if got := ValidTransition(d, from, to); got != want {
					t.Errorf("ValidTransition(%s, %s, %s) = %v, want %v", d, from, to, got, want)
				}
			}
		}
	}
	if ValidTransition("sideways", StateRinging, StateEnded) {
		t.Error("unknown direction must not transition")
	}
}

func TestEndedIsTerminalAndStatesOnlyMoveForward(t *testing.T) {
	order := map[CallState]int{StateRinging: 0, StatePending: 0, StateAssistant: 1, StateScreening: 2, StateAnswering: 3, StateDialing: 3,
		StateConnected: 4, StateEnded: 5}
	// The only steps back: a call the assistant had that no phone took (a
	// put-through nobody answered, or a winner whose join leg failed)
	// returns to the assistant.
	back := map[[2]CallState]bool{{StateScreening, StateAssistant}: true, {StateAnswering, StateAssistant}: true}
	for _, d := range AllDirections {
		for _, from := range AllCallStates {
			for _, to := range AllCallStates {
				if ValidTransition(d, from, to) && order[to] <= order[from] && !(d == DirectionInbound && back[[2]CallState{from, to}]) {
					t.Errorf("%s: %s -> %s goes backwards", d, from, to)
				}
			}
			if ValidTransition(d, StateEnded, from) {
				t.Errorf("%s: ended -> %s must be impossible", d, from)
			}
		}
	}
}

func TestInitialStateAndActive(t *testing.T) {
	if InitialState(DirectionInbound) != StateRinging || InitialState(DirectionOutbound) != StatePending {
		t.Fatal("initial states")
	}
	for _, s := range AllCallStates {
		if s.Ringing() != (s == StateRinging || s == StateScreening) {
			t.Errorf("%s.Ringing() = %v", s, s.Ringing())
		}
	}
	for _, s := range AllCallStates {
		if s.Active() == (s == StateEnded) {
			t.Errorf("%s.Active() = %v", s, s.Active())
		}
	}
}

func TestEndReasonsPerState(t *testing.T) {
	type key struct {
		d    Direction
		from CallState
	}
	want := map[key][]EndReason{
		{DirectionInbound, StateRinging}: {EndCallerCancelled, EndTimeout, EndDeclined, EndNoDevices, EndLineBusy, EndQuietHours,
			EndAssistantFailed, EndServiceRestart}, // assistant_failed: it couldn't start for a call sent to it
		{DirectionInbound, StateAnswering}:  {EndCallerCancelled, EndAnswerFailed, EndCancelled, EndServiceRestart},
		{DirectionInbound, StateConnected}:  {EndCompleted, EndServiceRestart},
		{DirectionInbound, StateAssistant}:  {EndAssistant, EndAssistantFailed, EndServiceRestart},
		{DirectionInbound, StateScreening}:  {EndCallerCancelled, EndServiceRestart},
		{DirectionOutbound, StatePending}:   {EndCancelled, EndSetupFailed, EndServiceRestart},
		{DirectionOutbound, StateDialing}:   {EndCancelled, EndTimeout, EndRemoteBusy, EndRemoteUnavailable, EndSetupFailed, EndServiceRestart},
		{DirectionOutbound, StateConnected}: {EndCompleted, EndServiceRestart},
	}
	for _, d := range AllDirections {
		for _, from := range AllCallStates {
			for _, r := range AllEndReasons {
				exp := containsValue(want[key{d, from}], r)
				if got := ValidEndReason(d, from, r); got != exp {
					t.Errorf("ValidEndReason(%s, %s, %s) = %v, want %v", d, from, r, got, exp)
				}
			}
		}
	}
	// Every reason is reachable from somewhere.
	for _, r := range AllEndReasons {
		reachable := false
		for _, list := range want {
			reachable = reachable || containsValue(list, r)
		}
		if !reachable {
			t.Errorf("end reason %s can never happen", r)
		}
	}
}

func TestTrunkHangupCauses(t *testing.T) {
	want := map[EndReason]int{
		EndCompleted:         16,
		EndCallerCancelled:   0,
		EndTimeout:           19,
		EndDeclined:          17,
		EndNoDevices:         20,
		EndLineBusy:          17,
		EndAnswerFailed:      19,
		EndCancelled:         19,
		EndRemoteBusy:        31,
		EndRemoteUnavailable: 31,
		EndSetupFailed:       31,
		EndServiceRestart:    41,
		EndQuietHours:        17, // busy: Odido's busy forwarding takes the caller to voicemail at once
		EndAssistant:         16, // the assistant answered the trunk leg: a normal end
		EndAssistantFailed:   16, // after the assistant answered
	}
	for _, r := range AllEndReasons {
		w, ok := want[r]
		if !ok {
			t.Errorf("no expected cause for %s", r)
			continue
		}
		if got := TrunkHangupCause(r); got != w {
			t.Errorf("TrunkHangupCause(%s) = %d, want %d", r, got, w)
		}
		if got := InboundTrunkHangupCause(r, true); got != w {
			t.Errorf("InboundTrunkHangupCause(%s, answered) = %d, want %d", r, got, w)
		}
		// Before the assistant answered, only assistant_failed differs:
		// busy, so Odido's voicemail takes the caller at once.
		before := w
		if r == EndAssistantFailed {
			before = CauseUserBusy
		}
		if got := InboundTrunkHangupCause(r, false); got != before {
			t.Errorf("InboundTrunkHangupCause(%s, not answered) = %d, want %d", r, got, before)
		}
	}
}

func TestDeviceCallStateShouldRing(t *testing.T) {
	for _, s := range AllDeviceCallStates {
		if s.ShouldRing() != (s == DeviceRinging) {
			t.Errorf("%s.ShouldRing() = %v", s, s.ShouldRing())
		}
	}
}

func TestErrorCodes(t *testing.T) {
	seen := map[ErrorCode]bool{}
	for _, c := range AllErrorCodes {
		if seen[c] {
			t.Errorf("duplicate code %s", c)
		}
		seen[c] = true
		st := c.HTTPStatus()
		if st < 400 || st > 599 {
			t.Errorf("%s: status %d", c, st)
		}
		if st == http.StatusInternalServerError && c != ErrInternal {
			t.Errorf("%s falls through to 500", c)
		}
	}
	if ErrorCode("nope").HTTPStatus() != 500 {
		t.Error("unknown codes must be 500")
	}
}

func TestEnumsAreUnique(t *testing.T) {
	check := func(name string, vals []string) {
		seen := map[string]bool{}
		for _, v := range vals {
			if v == "" || seen[v] {
				t.Errorf("%s: empty or duplicate %q", name, v)
			}
			seen[v] = true
		}
	}
	for name, vals := range enumSchemas() {
		check(name, vals)
	}
}
