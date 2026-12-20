package whatsapp

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

func TestRecentContextBoundsAndPrivacy(t *testing.T) {
	last := sampleInboundMsg()
	last.Text = "Hoe laat zei je ook alweer?"
	chat := sampleChat(&last)
	first := sampleOutboundMsg(testDev1)
	first.Text = "Kwart over zeven"
	first.Status = contract.WhatsAppSent
	first.CreatedAt = last.CreatedAt.Add(-time.Minute)
	page := contract.WhatsAppMessagesResponse{Chat: chat, Messages: []contract.WhatsAppMessage{last, first}}
	got := RecentContext(page, last.MessageID, last.CreatedAt)
	if got.Group || !slices.Equal(got.Turns, []Turn{{"me", first.Text}, {"them", last.Text}}) {
		t.Fatal("wrong speaker order")
	}
	page.Chat.Kind = contract.WhatsAppChatGroup
	page.Messages[0].Sender = &contract.WhatsAppSender{Name: "Secret", Phone: "+31612345678"}
	page.Messages = append(page.Messages, page.Messages[0])
	got = RecentContext(page, last.MessageID, last.CreatedAt)
	b, _ := json.Marshal(got)
	if !got.Group || len(got.Turns) != 3 || got.Turns[0].From != got.Turns[2].From || strings.Contains(string(b), "Secret") || strings.Contains(string(b), "316") || strings.Contains(string(b), "wm_") {
		t.Fatal("group metadata reached OpenAI")
	}
	page.Messages[1].Revoked = true
	if n := len(RecentContext(page, last.MessageID, last.CreatedAt).Turns); n != 1 {
		t.Errorf("looked past a revoked turn: %d", n)
	}
	page.Messages[1] = first
	page.Messages[1].Status = contract.WhatsAppUncertain
	if len(RecentContext(page, last.MessageID, last.CreatedAt).Turns) != 1 {
		t.Error("uncertain text sent as context")
	}
	page.Messages[1] = first
	for len(page.Messages) < 20 {
		page.Messages = append(page.Messages, last)
	}
	if len(RecentContext(page, last.MessageID, last.CreatedAt).Turns) != SuggestionWindow {
		t.Fatal("unbounded context")
	}
	for name, change := range map[string]func(*contract.WhatsAppMessage){
		"deleted":          func(m *contract.WhatsAppMessage) { m.Revoked = true },
		"photo caption":    func(m *contract.WhatsAppMessage) { m.Kind = contract.WhatsAppKindPhoto },
		"already answered": func(m *contract.WhatsAppMessage) { m.Direction = contract.DirectionOutbound },
		"too long":         func(m *contract.WhatsAppMessage) { m.Text = strings.Repeat("X", 501) },
		"partial":          func(m *contract.WhatsAppMessage) { m.Truncated = true },
		"payment":          func(m *contract.WhatsAppMessage) { m.Text = "Did you pay that bill already?" },
		"payment nl":       func(m *contract.WhatsAppMessage) { m.Text = "Heb je de factuur al betaald?" },
		"reaction":         func(m *contract.WhatsAppMessage) { m.Text = "👍🏽 ❤️" },
		"short pin":        func(m *contract.WhatsAppMessage) { m.Text = " 1 2 3 4 " },
		"unicode pin":      func(m *contract.WhatsAppMessage) { m.Text = "１２３４" },
		"code nl":          func(m *contract.WhatsAppMessage) { m.Text = "Je code is 1234" },
		"code":             func(m *contract.WhatsAppMessage) { m.Text = "Je verificatiecode is 1234" },
		"link":             func(m *contract.WhatsAppMessage) { m.Text = "Go to https://example.org" },
		"telephone":        func(m *contract.WhatsAppMessage) { m.Text = "Call +31 6 1234 5678" },
		"different chat":   func(m *contract.WhatsAppMessage) { m.ChatID = "wrong" },
		"old":              func(m *contract.WhatsAppMessage) { m.CreatedAt = m.CreatedAt.Add(-25 * time.Hour) },
	} {
		page.Messages[0] = last
		change(&page.Messages[0])
		if len(RecentContext(page, last.MessageID, last.CreatedAt).Turns) != 0 {
			t.Errorf("provider would receive %s", name)
		}
	}
}

type suggestionTransport func(*http.Request) (*http.Response, error)

func (f suggestionTransport) RoundTrip(req *http.Request) (*http.Response, error) { return f(req) }

// openAIResponse builds a Responses API body: a reasoning item, then the
// given message items.
func openAIResponse(status string, items ...any) string {
	b, _ := json.Marshal(map[string]any{"object": "response", "status": status, "output": append([]any{map[string]any{"type": "reasoning", "summary": []any{}}}, items...)})
	return string(b)
}

func openAIMessage(parts ...any) map[string]any {
	return map[string]any{"type": "message", "role": "assistant", "status": "completed", "content": parts}
}

func outputText(text string) map[string]string {
	return map[string]string{"type": "output_text", "text": text}
}

func TestGeneratedRepliesOrSilence(t *testing.T) {
	if OpenAISuggestions("") != nil {
		t.Error("missing key should disable suggestions")
	}
	chat := ReplyContext{Turns: []Turn{{"them", "Welke ingang?"}}}
	ok := func(reply string) string { return openAIResponse("completed", openAIMessage(outputText(reply))) }
	for _, tc := range []struct {
		name, body string
		status     int
		want       []string
	}{
		{"reply", ok(`{"replies":["Bij de brug!"]}`), 200, []string{"Bij de brug!"}},
		{"split text", openAIResponse("completed", openAIMessage(outputText(`{"replies":`), outputText(`["Bij de brug!"]}`))), 200, []string{"Bij de brug!"}},
		{"silence", ok(`{"replies":[]}`), 200, nil},
		{"credentials", ok(`{"replies":["Code 123456"]}`), 200, nil},
		{"bare pin", ok(`{"replies":["1245"]}`), 200, nil},
		{"duplicate", ok(`{"replies":["Hoi","hoi"]}`), 200, nil},
		{"repeat", ok(`{"replies":["Welke ingang?"]}`), 200, nil},
		{"too many", ok(`{"replies":["a","b","c","d"]}`), 200, nil},
		{"bad shape", ok(`{"replies":"OK"}`), 200, nil},
		{"multi line", ok(`{"replies":["Hi\nbye"]}`), 200, nil},
		{"incomplete", openAIResponse("incomplete", openAIMessage(outputText(`{"replies":["Hoi"]}`))), 200, nil},
		{"failed", openAIResponse("failed"), 200, nil},
		{"refusal", openAIResponse("completed", openAIMessage(outputText(`{"replies":["Hoi"]}`), map[string]string{"type": "refusal", "refusal": "no"})), 200, nil},
		{"message incomplete", openAIResponse("completed", map[string]any{"type": "message", "role": "assistant", "status": "incomplete", "content": []any{outputText(`{"replies":["Hoi"]}`)}}), 200, nil},
		{"two messages", openAIResponse("completed", openAIMessage(outputText(`{"replies":["Hoi"]}`)), openAIMessage(outputText(`{"replies":["Hoi"]}`))), 200, nil},
		{"no message", openAIResponse("completed"), 200, nil},
		{"tool call", openAIResponse("completed", map[string]any{"type": "function_call", "name": "x", "arguments": "{}"}, openAIMessage(outputText(`{"replies":["Hoi"]}`))), 200, nil},
		{"unavailable", ok(`{"replies":["Hoi"]}`), 503, nil},
		{"rate limited", ok(`{"replies":["Hoi"]}`), 429, nil},
		{"over cap", strings.Repeat(" ", maxResponse) + ok(`{"replies":["Hoi"]}`), 200, nil},
	} {
		t.Run(tc.name, func(t *testing.T) {
			calls := 0
			client := &http.Client{Transport: suggestionTransport(func(r *http.Request) (*http.Response, error) {
				calls++
				raw, _ := io.ReadAll(r.Body)
				if r.Method != "POST" || r.URL.String() != suggestionURL || r.Header.Get("Authorization") != "Bearer test-key" || strings.Contains(string(raw), "test-key") {
					t.Error("wrong provider request")
				}
				checkOpenAIRequest(t, raw, chat)
				return &http.Response{StatusCode: tc.status, Body: io.NopCloser(strings.NewReader(tc.body))}, nil
			})}
			if got := generate(context.Background(), client, "test-key", chat); !slices.Equal(got, tc.want) || calls != 1 {
				t.Errorf("wanted %d replies from one call, got %d from %d", len(tc.want), len(got), calls)
			}
		})
	}
}

// checkOpenAIRequest: the fixed model, nothing stored, a strict schema, the
// chat only as input data and no tools or conversation state.
func checkOpenAIRequest(t *testing.T, raw []byte, chat ReplyContext) {
	t.Helper()
	var body struct {
		Model        string
		Instructions string
		Input        string
		Store        *bool
		MaxTokens    int `json:"max_output_tokens"`
		Text         struct {
			Format struct {
				Type   string
				Strict bool
				Schema struct {
					AdditionalProperties *bool
					Required             []string
					Properties           struct {
						Replies struct{ MaxItems int }
					}
				}
			}
		}
	}
	if err := json.Unmarshal(raw, &body); err != nil {
		t.Fatal(err)
	}
	var input ReplyContext
	if json.Unmarshal([]byte(body.Input), &input) != nil || !slices.Equal(input.Turns, chat.Turns) {
		t.Error("input is not exactly the reply context")
	}
	f := body.Text.Format
	if body.Model != "gpt-5.4-mini" || body.Store == nil || *body.Store || body.Instructions != replyPrompt || body.MaxTokens <= 0 ||
		f.Type != "json_schema" || !f.Strict || f.Schema.AdditionalProperties == nil || *f.Schema.AdditionalProperties ||
		!slices.Equal(f.Schema.Required, []string{"replies"}) || f.Schema.Properties.Replies.MaxItems != contract.MaxWhatsAppSuggestions {
		t.Errorf("unsafe request settings: %s", raw)
	}
	var fields map[string]json.RawMessage
	_ = json.Unmarshal(raw, &fields)
	for _, k := range []string{"tools", "previous_response_id", "conversation", "background", "include", "metadata", "user", "prompt_cache_key", "safety_identifier"} {
		if _, ok := fields[k]; ok {
			t.Errorf("request sends %q", k)
		}
	}
}

func TestSuggestionsGiveUpAtDeadline(t *testing.T) {
	client := &http.Client{Transport: suggestionTransport(func(r *http.Request) (*http.Response, error) {
		<-r.Context().Done()
		return nil, r.Context().Err()
	})}
	ctx, cancel := context.WithTimeout(context.Background(), 50*time.Millisecond)
	defer cancel()
	start := time.Now()
	if got := generate(ctx, client, "test-key", ReplyContext{Turns: []Turn{{"them", "Hoi?"}}}); got != nil {
		t.Error("replies after the deadline")
	}
	if time.Since(start) > 2*time.Second {
		t.Error("ignored the caller's deadline")
	}
	if generate(context.Background(), &http.Client{Transport: suggestionTransport(func(*http.Request) (*http.Response, error) {
		t.Error("called OpenAI without context")
		return nil, nil
	})}, "test-key", ReplyContext{}) != nil {
		t.Error("replies without context")
	}
}
