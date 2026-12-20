package engine

import (
	"errors"
	"strings"
	"testing"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/receptionist"
)

func TestAssistantFailureDiagnosticsArePrivate(t *testing.T) {
	const canary = "private-provider-response"
	for _, stage := range []string{"prepare", "media", "session"} {
		t.Run(stage, func(t *testing.T) {
			env := newAssistantEnv(t, nil)
			want := "unknown"
			switch stage {
			case "prepare":
				env.ast.prepareErr = errors.Join(receptionist.ErrLiveUnauthorized, errors.New(canary))
				want = "unauthorized"
			case "media":
				env.ast.connectErr = errors.New(canary)
			case "session":
				want = "eof"
			}
			env.simulateInbound("trunk-private", "+31612345678")
			if stage == "session" {
				s := env.session()
				env.running(s)
				s.finish <- receptionist.Outcome{Result: receptionist.ResultFailed, EndReason: receptionist.EndAIFailed, Error: "EOF " + canary}
				env.waitState(env.callID("trunk-private"), contract.StateEnded)
			}
			env.waitIdle()
			logs := env.logText()
			if strings.Contains(logs, canary) {
				t.Fatal("logged error text from outside Link")
			}
			if !strings.Contains(logs, `"assistant_error_category":"`+want+`"`) {
				t.Fatalf("missing error category %q", want)
			}
		})
	}
}

func TestSilentAssistantDiagnostic(t *testing.T) {
	if got := classifyOutcomeError("openai: no reply"); got != "no_reply" {
		t.Fatalf("silent session reported as %q", got)
	}
}
