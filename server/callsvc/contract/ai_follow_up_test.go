package contract

import (
	"encoding/json"
	"os"
	"testing"
)

// Both phones use these examples to choose a callback. Check the expected
// number and its origin against the server's outbound policy as it evolves.
func TestFollowUpCallbackPolicy(t *testing.T) {
	b, err := os.ReadFile("testdata/ai_follow_up.json")
	if err != nil {
		t.Fatal(err)
	}
	var cases struct {
		Callbacks []struct{ Caller, Message, Number, Source string }
	}
	if err := json.Unmarshal(b, &cases); err != nil {
		t.Fatal(err)
	}
	if len(cases.Callbacks) == 0 {
		t.Fatal("no callback examples")
	}
	for i, c := range cases.Callbacks {
		var number, source string
		if n, why := NormalizeOutbound(c.Message); why == "" {
			number, source = n, "message"
		} else if n, why := NormalizeOutbound(c.Caller); why == "" {
			number, source = n, "caller"
		}
		if number != c.Number || source != c.Source {
			t.Errorf("callback %d disagrees with outbound policy", i)
		}
	}
}
