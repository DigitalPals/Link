package contract

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"net/url"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"testing"
	"time"
	"unicode"
)

const (
	whatsAppRulesFile = "testdata/whatsapp_rules.json"
	whatsAppEnumsFile = "testdata/whatsapp_enums.json"
	whatsAppBridgeDir = "testdata/whatsapp_bridge"

	testChatAnna  = WhatsAppChatID("wc_4f1d2c3b5a6978e0a1b2c3d4e5f60718")
	testChatTexel = WhatsAppChatID("wc_9a8b7c6d5e4f30211203a4b5c6d7e8f9")
	testWAMessage = WhatsAppMessageID("wm_8e7d6c5b4a39281706f5e4d3c2b1a090")
	testWAEpoch   = "3f9a1c0e7b2d4a68"
)

// validateWhatsAppFixture checks the WhatsApp fixtures (validateFixture).
func validateWhatsAppFixture(t *testing.T, v any) {
	t.Helper()
	check := func(what string, fe *FieldError) {
		t.Helper()
		if fe != nil {
			t.Errorf("%s invalid: %v", what, fe)
		}
	}
	switch x := v.(type) {
	case WhatsAppStatus:
		check("status", x.Validate())
	case WhatsAppSettingsPatch:
		check("settings patch", x.Validate())
	case WhatsAppLinkCode:
		check("link code", x.Validate())
		if !strings.Contains(x.Code, "EXAMPLE") {
			t.Error("a link code fixture must be visibly made up")
		}
	case WhatsAppUnlinkRequest:
		check("unlink request", x.Validate())
	case WhatsAppUnlinkResponse:
		check("unlink response", x.Validate())
	case WhatsAppChatsResponse:
		check("chats", x.Validate())
		checkWhatsAppCursor(t, x.Cursor)
	case WhatsAppChatResponse:
		check("chat", x.Chat.Validate())
	case WhatsAppMessagesResponse:
		check("messages", x.Validate())
		checkWhatsAppCursor(t, x.Cursor)
	case WhatsAppMessageResponse:
		check("message", x.Message.Validate())
	case WhatsAppPhoto:
		check("jpeg", ValidateWhatsAppPhoto(x.JPEG))
	case SendWhatsAppPhotoRequest:
		if x.JPEG == nil {
			t.Error("missing photo")
		}
		_, _, fe := (SendWhatsAppRequest{ChatID: x.ChatID, Text: x.Text, JPEG: x.JPEG}).Validate()
		check("send photo", fe)
	case WhatsAppSuggestionsRequest:
		if x.Provider != "openai" || !x.MessageID.Valid() {
			t.Error("invalid suggestion target")
		}
	case WhatsAppSuggestions:
		check("suggestions", x.Validate())
	case SendWhatsAppRequest:
		if _, _, fe := x.Validate(); fe != nil {
			t.Errorf("send request invalid: %v", fe)
		}
	case WhatsAppReadRequest:
		check("read request", x.Validate())
	case WhatsAppTypingRequest:
		check("typing request", x.Validate())
	case WhatsAppSearchRequest:
		if _, fe := x.Validate(); fe != nil {
			t.Errorf("search request invalid: %v", fe)
		}
	case WhatsAppSearchResponse:
		check("search response", x.Validate())
	case WhatsAppLookupRequest:
		if _, fe := x.Validate(); fe != nil {
			t.Errorf("lookup request invalid: %v", fe)
		}
	case WhatsAppLookupResponse:
		check("lookup response", x.Validate())
	case WhatsAppChanges:
		check("changes", x.Validate())
		checkWhatsAppCursor(t, x.Cursor)
	case WhatsAppEvent:
		check("event", x.Validate())
	default:
		t.Errorf("no WhatsApp check for %T", v)
	}
}

func checkWhatsAppCursor(t *testing.T, s string) {
	t.Helper()
	if c, ok := ParseWhatsAppChangesCursor(s); !ok || c.Epoch != testWAEpoch {
		t.Errorf("cursor %q is not a changes cursor of the fixtures' store", s)
	}
}

type whatsAppRules struct {
	Text []struct {
		About   string  `json:"about"`
		In      string  `json:"in"`
		Pad     int     `json:"pad"`
		Want    *string `json:"want"`
		Problem *string `json:"problem"`
	} `json:"text"`
	Numbers []struct {
		About string  `json:"about"`
		In    string  `json:"in"`
		Want  *string `json:"want"`
	} `json:"numbers"`
}

func readWhatsAppRules(t *testing.T) whatsAppRules {
	t.Helper()
	b, err := os.ReadFile(whatsAppRulesFile)
	if err != nil {
		t.Fatal(err)
	}
	var r whatsAppRules
	dec := json.NewDecoder(bytes.NewReader(b))
	dec.DisallowUnknownFields()
	var raw struct {
		Description string          `json:"description"`
		Text        json.RawMessage `json:"text"`
		Numbers     json.RawMessage `json:"numbers"`
	}
	if err := dec.Decode(&raw); err != nil {
		t.Fatal(err)
	}
	if err := json.Unmarshal(b, &r); err != nil {
		t.Fatal(err)
	}
	if len(r.Text) < 20 || len(r.Numbers) < 20 {
		t.Fatal("the WhatsApp rules file lost its vectors")
	}
	return r
}

// TestWhatsAppEnumsFile keeps testdata/whatsapp_enums.json, which the Kotlin
// and Swift tests read (the Mac's copy has no openapi.json), equal to the Go
// lists that TestOpenAPIEnumsMatchGo ties to openapi.json.
func TestWhatsAppEnumsFile(t *testing.T) {
	raw, err := os.ReadFile(whatsAppEnumsFile)
	if err != nil {
		t.Fatal(err)
	}
	var file struct {
		Description string              `json:"description"`
		Enums       map[string][]string `json:"enums"`
	}
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&file); err != nil {
		t.Fatal(err)
	}
	want := map[string][]string{}
	for name, values := range enumSchemas() {
		if strings.HasPrefix(name, "WhatsApp") {
			want[name] = values
		}
	}
	if !reflect.DeepEqual(file.Enums, want) {
		t.Errorf("%s:\n got %v\nwant %v", whatsAppEnumsFile, file.Enums, want)
	}
}

// TestWhatsAppRulesVectors runs testdata/whatsapp_rules.json, which the
// Kotlin and Swift ports run too.
func TestWhatsAppRulesVectors(t *testing.T) {
	r := readWhatsAppRules(t)
	for _, tc := range r.Text {
		if (tc.Want == nil) == (tc.Problem == nil) {
			t.Errorf("%s: exactly one of want and problem", tc.About)
			continue
		}
		pad := strings.Repeat("a", tc.Pad)
		got, problem := ValidateWhatsAppText(pad + tc.In)
		if tc.Want != nil {
			if problem != WhatsAppTextOK || got != pad+*tc.Want {
				t.Errorf("%s: got %q (%q), want %q", tc.About, got, problem, *tc.Want)
			}
		} else if string(problem) != *tc.Problem || got != "" {
			t.Errorf("%s: problem %q, want %q", tc.About, problem, *tc.Problem)
		}
	}
	for _, tc := range r.Numbers {
		got, ok := NormalizeWhatsAppNumber(tc.In)
		switch {
		case tc.Want == nil && ok:
			t.Errorf("%s: %q accepted as %q", tc.About, tc.In, got)
		case tc.Want != nil && (!ok || got != *tc.Want):
			t.Errorf("%s: %q = %q (%v), want %q", tc.About, tc.In, got, ok, *tc.Want)
		}
	}
}

func TestWhatsAppTextGoOnly(t *testing.T) {
	if _, p := ValidateWhatsAppText("a\xffb"); p != WhatsAppTextUnsupported {
		t.Errorf("invalid UTF-8: %q", p)
	}
	if MaxWhatsAppTextChars*4+64 > MaxRequestBodyBytes {
		t.Error("a longest text in 4-byte characters must fit the request body cap")
	}
	if DefaultWhatsAppLimits.MaxTextChars != MaxWhatsAppTextChars {
		t.Error("the status limits are the contract's")
	}
	for r := rune(0); r <= 0x3000; r++ {
		if whatsAppSpace(r) != unicode.IsSpace(r) {
			t.Errorf("whatsAppSpace(%U) differs from unicode.IsSpace", r)
		}
	}
}

func TestWhatsAppIDs(t *testing.T) {
	for i := 0; i < 20; i++ {
		if c, m := NewWhatsAppChatID(), NewWhatsAppMessageID(); !c.Valid() || !m.Valid() {
			t.Fatalf("new ids %q %q invalid", c, m)
		}
		if e := NewWhatsAppEpoch(); len(e) != WhatsAppEpochLength || !isLowerHexString(e) {
			t.Fatalf("new epoch %q invalid", e)
		}
	}
	for _, bad := range []string{
		"", "wc_", "wc_4F1D2C3B5A6978E0A1B2C3D4E5F60718", "wc_4f1d2c3b5a6978e0a1b2c3d4e5f6071",
		"wc_4f1d2c3b5a6978e0a1b2c3d4e5f607181", "wm_4f1d2c3b5a6978e0a1b2c3d4e5f60718",
		"31612345678@s.whatsapp.net", "wc_4f1d2c3b5a6978e0a1b2c3d4e5f6071g",
	} {
		if WhatsAppChatID(bad).Valid() {
			t.Errorf("chat id %q accepted", bad)
		}
	}
	if !testChatAnna.Valid() || WhatsAppMessageID(testChatAnna).Valid() || !testWAMessage.Valid() {
		t.Error("prefixes keep chat and message ids apart")
	}
}

func TestWhatsAppStates(t *testing.T) {
	linked := map[WhatsAppState]bool{WhatsAppConnecting: true, WhatsAppConnected: true, WhatsAppDisconnected: true,
		WhatsAppBlocked: true, WhatsAppPaused: true}
	for _, s := range AllWhatsAppStates {
		if s.Linked() != linked[s] {
			t.Errorf("%s.Linked() = %v", s, s.Linked())
		}
		canLink := !linked[s] && s != WhatsAppUnavailable
		if s.CanLink() != canLink {
			t.Errorf("%s.CanLink() = %v", s, s.CanLink())
		}
		if s.CanUnlink() != (linked[s] || s == WhatsAppLoggedOut) {
			t.Errorf("%s.CanUnlink() = %v", s, s.CanUnlink())
		}
	}
	if fe := UnavailableWhatsAppStatus().Validate(); fe != nil {
		t.Errorf("unavailable status: %v", fe)
	}
	at := time.Date(2026, 12, 18, 20, 15, 0, 0, time.UTC)
	acc := &WhatsAppAccount{NumberRedacted: RedactNumber("+31612345678"), LinkedAt: at}
	bad := []WhatsAppStatus{
		{State: "gone", Limits: DefaultWhatsAppLimits},
		{State: WhatsAppConnected, Limits: DefaultWhatsAppLimits},                           // linked without account
		{State: WhatsAppUnlinked, Account: acc, Limits: DefaultWhatsAppLimits},              // account while unlinked
		{State: WhatsAppPaused, Account: acc, Syncing: true, Limits: DefaultWhatsAppLimits}, // syncing while paused
		{State: WhatsAppConnected, Account: acc, UnreadChats: 2, UnreadMessages: 1, Limits: DefaultWhatsAppLimits},
		{State: WhatsAppConnected, Account: acc},
	}
	for i, s := range bad {
		if s.Validate() == nil {
			t.Errorf("bad status %d accepted", i)
		}
	}
	if strings.Contains(acc.NumberRedacted, "12345") {
		t.Error("the account number is redacted")
	}
}

func TestWhatsAppStatusTransitions(t *testing.T) {
	allowed := map[WhatsAppMessageStatus][]WhatsAppMessageStatus{
		WhatsAppQueued:    {WhatsAppSending, WhatsAppSent, WhatsAppDelivered, WhatsAppRead, WhatsAppFailed},
		WhatsAppSending:   {WhatsAppSent, WhatsAppDelivered, WhatsAppRead, WhatsAppFailed, WhatsAppUncertain},
		WhatsAppSent:      {WhatsAppDelivered, WhatsAppRead},
		WhatsAppDelivered: {WhatsAppRead},
		WhatsAppUncertain: {WhatsAppSent, WhatsAppDelivered, WhatsAppRead, WhatsAppFailed},
	}
	for _, from := range AllWhatsAppMessageStatuses {
		for _, to := range AllWhatsAppMessageStatuses {
			want := containsValue(allowed[from], to)
			if from.CanBecome(to) != want {
				t.Errorf("%s -> %s = %v, want %v", from, to, !want, want)
			}
		}
	}
	for _, s := range AllWhatsAppMessageStatuses {
		if s.Acknowledged() != (s == WhatsAppSent || s == WhatsAppDelivered || s == WhatsAppRead) {
			t.Errorf("%s.Acknowledged()", s)
		}
	}
}

func testWhatsAppMessage() WhatsAppMessage {
	return WhatsAppMessage{
		MessageID: testWAMessage, ChatID: testChatAnna, Version: 3, Direction: DirectionOutbound,
		Kind: WhatsAppKindText, Text: "On my way", Status: WhatsAppSent, Origin: WhatsAppFromLink,
		SentBy:    &HandledBy{DeviceID: testDev1, Name: "iPhone Duo"},
		CreatedAt: time.Date(2026, 12, 19, 9, 42, 0, 0, time.UTC),
	}
}

func TestWhatsAppMessageValidate(t *testing.T) {
	if fe := testWhatsAppMessage().Validate(); fe != nil {
		t.Fatalf("base message: %v", fe)
	}
	inbound := func(m *WhatsAppMessage) {
		m.Direction, m.Status, m.Origin, m.SentBy = DirectionInbound, WhatsAppReceived, "", nil
	}
	group := testWhatsAppMessage()
	inbound(&group)
	group.Sender = &WhatsAppSender{Name: "Noor Bakker", Phone: "+31634567890"}
	group.Truncated = true
	if fe := group.Validate(); fe != nil {
		t.Fatalf("inbound group message: %v", fe)
	}
	early := time.Date(2026, 12, 19, 9, 41, 0, 0, time.UTC)
	cases := map[string]func(m *WhatsAppMessage){
		"outbound received":     func(m *WhatsAppMessage) { m.Status = WhatsAppReceived },
		"inbound sent":          func(m *WhatsAppMessage) { inbound(m); m.Status = WhatsAppSent },
		"inbound with origin":   func(m *WhatsAppMessage) { inbound(m); m.Origin = WhatsAppFromPrimary },
		"outbound no origin":    func(m *WhatsAppMessage) { m.Origin, m.SentBy = "", nil },
		"sent_by not from link": func(m *WhatsAppMessage) { m.Origin = WhatsAppFromPrimary },
		"failed without why":    func(m *WhatsAppMessage) { m.Status = WhatsAppFailed },
		"why without failed":    func(m *WhatsAppMessage) { m.Failure = WhatsAppFailureRejected },
		"unknown failure":       func(m *WhatsAppMessage) { m.Status, m.Failure = WhatsAppFailed, "lost" },
		"empty text":            func(m *WhatsAppMessage) { m.Text = "" },
		"revoked with text":     func(m *WhatsAppMessage) { m.Revoked = true },
		"truncated outbound":    func(m *WhatsAppMessage) { m.Truncated = true },
		"duration on text":      func(m *WhatsAppMessage) { m.DurationSeconds = 3 },
		"sender on outbound":    func(m *WhatsAppMessage) { m.Sender = &WhatsAppSender{Name: "Noor"} },
		"link sends no video":   func(m *WhatsAppMessage) { m.Kind = WhatsAppKindVideo },
		"text with photo":       func(m *WhatsAppMessage) { m.PhotoAvailable = true },
		"revoked photo": func(m *WhatsAppMessage) {
			m.Kind, m.Text, m.PhotoAvailable, m.Revoked = WhatsAppKindPhoto, "", true, true
		},
		"unknown kind":           func(m *WhatsAppMessage) { m.Kind = "gif" },
		"sent before created":    func(m *WhatsAppMessage) { m.SentAt = &early },
		"edited before created":  func(m *WhatsAppMessage) { m.EditedAt = &early },
		"no version":             func(m *WhatsAppMessage) { m.Version = 0 },
		"jid as chat id":         func(m *WhatsAppMessage) { m.ChatID = "31612345678@s.whatsapp.net" },
		"sender with bad number": func(m *WhatsAppMessage) { inbound(m); m.Sender = &WhatsAppSender{Phone: "0612345678"} },
		"text over the cap": func(m *WhatsAppMessage) {
			inbound(m)
			m.Text = strings.Repeat("x", MaxWhatsAppStoredTextChars+1)
		},
	}
	for name, mutate := range cases {
		m := testWhatsAppMessage()
		mutate(&m)
		if m.Validate() == nil {
			t.Errorf("%s: accepted", name)
		}
	}
	voice := testWhatsAppMessage()
	inbound(&voice)
	voice.Kind, voice.Text, voice.DurationSeconds = WhatsAppKindVoice, "", 14
	if fe := voice.Validate(); fe != nil {
		t.Errorf("voice note: %v", fe)
	}
}

func TestWhatsAppChatValidate(t *testing.T) {
	at := time.Date(2026, 12, 19, 9, 42, 0, 0, time.UTC)
	m := testWhatsAppMessage()
	base := WhatsAppChat{ChatID: testChatAnna, Version: 5, Kind: WhatsAppChatDirect, Phone: "+31612345678",
		CanSend: true, LastActivityAt: at, LastMessage: &m}
	if fe := base.Validate(); fe != nil {
		t.Fatal(fe)
	}
	cases := map[string]func(c *WhatsAppChat){
		"group with phone":        func(c *WhatsAppChat) { c.Kind = WhatsAppChatGroup },
		"direct with members":     func(c *WhatsAppChat) { c.Members = 2 },
		"bad phone":               func(c *WhatsAppChat) { c.Phone = "+31 6 12345678" },
		"last message elsewhere":  func(c *WhatsAppChat) { c.ChatID = testChatTexel },
		"last message newer":      func(c *WhatsAppChat) { c.Version = 2 },
		"negative unread":         func(c *WhatsAppChat) { c.Unread = -1 },
		"no activity":             func(c *WhatsAppChat) { c.LastActivityAt = time.Time{} },
		"name with control chars": func(c *WhatsAppChat) { c.Name = "Anna\u0007" },
		"name too long":           func(c *WhatsAppChat) { c.Name = strings.Repeat("n", MaxWhatsAppNameChars+1) },
	}
	for name, mutate := range cases {
		c := base
		mutate(&c)
		if c.Validate() == nil {
			t.Errorf("%s: accepted", name)
		}
	}
}

func TestWhatsAppRequests(t *testing.T) {
	sends := []struct {
		req    SendWhatsAppRequest
		target WhatsAppTarget
		text   string
		field  string
	}{
		{SendWhatsAppRequest{ChatID: testChatTexel, Text: "Hi\r\nall"}, WhatsAppTarget{ChatID: testChatTexel}, "Hi\nall", ""},
		{SendWhatsAppRequest{To: "06 1234 5678", Text: "Hi"}, WhatsAppTarget{Number: "+31612345678"}, "Hi", ""},
		{SendWhatsAppRequest{Text: "Hi"}, WhatsAppTarget{}, "", "to"},
		{SendWhatsAppRequest{ChatID: testChatAnna, To: "+31612345678", Text: "Hi"}, WhatsAppTarget{}, "", "to"},
		{SendWhatsAppRequest{ChatID: "120363012345678901@g.us", Text: "Hi"}, WhatsAppTarget{}, "", "chat_id"},
		{SendWhatsAppRequest{To: "612345678", Text: "Hi"}, WhatsAppTarget{}, "", "to"},
		{SendWhatsAppRequest{ChatID: testChatAnna, Text: " \n "}, WhatsAppTarget{}, "", "text"},
	}
	for i, tc := range sends {
		target, text, fe := tc.req.Validate()
		switch {
		case tc.field == "" && (fe != nil || target != tc.target || text != tc.text):
			t.Errorf("send %d: %+v %q %v", i, target, text, fe)
		case tc.field != "" && (fe == nil || fe.Code != ErrInvalidField || fe.Field != tc.field):
			t.Errorf("send %d: %v, want invalid_field %s", i, fe, tc.field)
		}
	}
	yes := true
	if (WhatsAppSettingsPatch{}).Validate() == nil || (WhatsAppSettingsPatch{ReadReceipts: &yes}).Validate() != nil {
		t.Error("a settings patch changes at least one setting")
	}
	if (WhatsAppUnlinkRequest{Confirm: "yes"}).Validate() == nil || (WhatsAppUnlinkRequest{}).Validate() == nil ||
		(WhatsAppUnlinkRequest{Confirm: WhatsAppUnlinkConfirmation}).Validate() != nil {
		t.Error("unlink needs its confirmation")
	}
	for _, s := range AllWhatsAppTypingStates {
		if ((WhatsAppTypingRequest{State: s}).Validate() == nil) != (s != WhatsAppRecording) {
			t.Errorf("typing request %s", s)
		}
	}
	if (WhatsAppReadRequest{Through: WhatsAppMessageID(testChatAnna)}).Validate() == nil {
		t.Error("read through a chat id")
	}
	if _, fe := (WhatsAppLookupRequest{To: "+31 6 1234 5678"}).Validate(); fe != nil {
		t.Error(fe)
	}
	if _, fe := (WhatsAppLookupRequest{To: "Anna"}).Validate(); fe == nil || fe.Field != "to" {
		t.Error("a lookup takes one number")
	}
	if (WhatsAppLinkCode{Code: "2@a b", ExpiresAt: time.Now()}).Validate() == nil ||
		(WhatsAppLinkCode{Code: strings.Repeat("A", MaxWhatsAppLinkCodeBytes+1), ExpiresAt: time.Now()}).Validate() == nil ||
		(WhatsAppLinkCode{Code: "2@abc"}).Validate() == nil {
		t.Error("a link code is printable ASCII, capped, with an expiry")
	}
}

func TestWhatsAppSearch(t *testing.T) {
	var req WhatsAppSearchRequest
	if err := json.Unmarshal(readFixture(t, "whatsapp_search_request.json"), &req); err != nil {
		t.Fatal(err)
	}
	s, fe := req.Validate()
	if fe != nil {
		t.Fatal(fe)
	}
	var resp WhatsAppSearchResponse
	if err := json.Unmarshal(readFixture(t, "whatsapp_search_response.json"), &resp); err != nil {
		t.Fatal(err)
	}
	for i, h := range resp.Hits {
		if h.Message == nil && !s.Matcher.Match(h.Chat.Name) {
			t.Errorf("chat hit %d does not match %q", i, req.Query)
		}
		if h.Message != nil && !s.Matcher.Match(h.Message.Text) {
			t.Errorf("message hit %d does not match %q", i, req.Query)
		}
	}
	for _, q := range []string{"", "   ", strings.Repeat("q", MaxHistorySearchQueryRunes+1)} {
		if _, fe := (WhatsAppSearchRequest{Query: q}).Validate(); fe == nil || fe.Field != "query" {
			t.Errorf("query %q accepted", q)
		}
	}
	chatCursor := WhatsAppPageCursor{At: time.UnixMilli(1797673261000).UTC(), ID: string(testChatAnna)}.String()
	if _, fe := (WhatsAppSearchRequest{Query: "texel", Before: &chatCursor}).Validate(); fe == nil || fe.Field != "before" {
		t.Error("search pages by message cursors only")
	}
}

func TestWhatsAppCursors(t *testing.T) {
	at := time.Date(2026, 12, 19, 9, 41, 0, 123e6, time.UTC)
	pc := WhatsAppPageCursor{At: at, ID: string(testWAMessage)}
	back, ok := ParseWhatsAppPageCursor(pc.String(), whatsAppMessageIDPrefix)
	if !ok || back != pc {
		t.Fatalf("page cursor round trip: %+v %v", back, ok)
	}
	ordered := pc
	ordered.CreatedSeq = 123
	if back, ok := ParseWhatsAppPageCursor(ordered.String(), whatsAppMessageIDPrefix); !ok || back != ordered {
		t.Fatal("message sequence lost in cursor")
	}
	before := ordered.String()
	if _, fe := (WhatsAppSearchRequest{Query: "texel", Before: &before}).Validate(); fe == nil {
		t.Error("search accepted a conversation cursor")
	}
	if _, ok := ParseWhatsAppPageCursor(pc.String(), whatsAppChatIDPrefix); ok {
		t.Error("a message cursor is no chat cursor")
	}
	if !pc.After(at, "wm_00000000000000000000000000000000") || pc.After(at.Add(time.Millisecond), string(testWAMessage)) {
		t.Error("After follows the newest-first order")
	}
	for _, bad := range []string{"", "!!", pc.String() + "=", strings.Repeat("A", 97),
		b64("1797673260123." + strings.ToUpper(string(testWAMessage))), b64("-1." + string(testWAMessage)),
		b64("01797673260123." + string(testWAMessage)), b64("1797673260123"),
	} {
		if _, ok := ParseWhatsAppPageCursor(bad, whatsAppMessageIDPrefix); ok {
			t.Errorf("page cursor %q accepted", bad)
		}
	}
	cc := WhatsAppChangesCursor{Epoch: testWAEpoch, Seq: 126}
	if cc.String() != "M2Y5YTFjMGU3YjJkNGE2OC4xMjY" {
		t.Errorf("changes cursor encoding %q", cc.String())
	}
	if back, ok := ParseWhatsAppChangesCursor(cc.String()); !ok || back != cc {
		t.Errorf("changes cursor round trip %+v", back)
	}
	for _, bad := range []string{"", b64(testWAEpoch + ".x"), b64(testWAEpoch + ".-1"), b64(testWAEpoch + ".01"),
		b64(strings.ToUpper(testWAEpoch) + ".1"), b64("3f9a1c0e7b2d4a6.1"), b64(testWAEpoch + ".1234567890123456789")} {
		if _, ok := ParseWhatsAppChangesCursor(bad); ok {
			t.Errorf("changes cursor %q accepted", bad)
		}
	}
	if WhatsAppChatNewer(at, testChatAnna, at, testChatTexel) != (testChatAnna > testChatTexel) {
		t.Error("the same millisecond orders by id descending")
	}
}

func b64(s string) string { return base64.RawURLEncoding.EncodeToString([]byte(s)) }

func TestWhatsAppQueries(t *testing.T) {
	q, fe := ParseWhatsAppChatsQuery(url.Values{})
	if fe != nil || q.Limit != DefaultWhatsAppPageLimit || q.Before != nil {
		t.Errorf("default chats query %+v %v", q, fe)
	}
	before := WhatsAppPageCursor{At: time.UnixMilli(1797667920000).UTC(), ID: string(testChatAnna)}.String()
	q, fe = ParseWhatsAppChatsQuery(url.Values{"limit": {"200"}, "before": {before}})
	if fe != nil || q.Limit != 200 || q.Before == nil || q.Before.ID != string(testChatAnna) {
		t.Errorf("chats query %+v %v", q, fe)
	}
	for _, bad := range []url.Values{
		{"limit": {"0"}}, {"limit": {"201"}}, {"limit": {"1", "2"}}, {"limit": {"+5"}}, {"before": {"x"}},
		{"q": {"anna"}}, {"before": {before, before}},
	} {
		if _, fe := ParseWhatsAppChatsQuery(bad); fe == nil {
			t.Errorf("chats query %v accepted", bad)
		}
	}
	if _, fe := ParseWhatsAppMessagesQuery(url.Values{"before": {before}}); fe == nil || fe.Field != "before" {
		t.Error("a chat cursor does not page messages")
	}
	since := WhatsAppChangesCursor{Epoch: testWAEpoch, Seq: 7}.String()
	cq, fe := ParseWhatsAppChangesQuery(url.Values{"since": {since}})
	if fe != nil || cq.Since.Seq != 7 || cq.Limit != DefaultWhatsAppChangesLimit {
		t.Errorf("changes query %+v %v", cq, fe)
	}
	for _, bad := range []url.Values{{}, {"since": {""}}, {"since": {since}, "limit": {"501"}}, {"since": {since}, "before": {"x"}}} {
		if _, fe := ParseWhatsAppChangesQuery(bad); fe == nil {
			t.Errorf("changes query %v accepted", bad)
		}
	}
}

func TestWhatsAppChangesAndEvents(t *testing.T) {
	var c WhatsAppChanges
	if err := json.Unmarshal(readFixture(t, "whatsapp_changes_response.json"), &c); err != nil {
		t.Fatal(err)
	}
	stale := c
	stale.Cursor = WhatsAppChangesCursor{Epoch: testWAEpoch, Seq: 123}.String()
	if stale.Validate() == nil {
		t.Error("a record newer than the cursor")
	}
	var e WhatsAppEvent
	if err := json.Unmarshal(readFixture(t, "whatsapp_event_message.json"), &e); err != nil {
		t.Fatal(err)
	}
	two := e
	two.ChatID = c.Chats[0].ChatID
	if !e.MessageID.Valid() || e.Validate() != nil {
		t.Fatal("missing message hint")
	}
	unknown := e
	unknown.Kind = "reaction"
	removedEmpty := WhatsAppEvent{Kind: WhatsAppEventRemoved}
	for i, bad := range []WhatsAppEvent{two, unknown, removedEmpty, {Kind: WhatsAppEventStatus}, {Kind: WhatsAppEventChat, ChatID: "bad"}, {Kind: WhatsAppEventMessage, MessageID: "bad"}} {
		if bad.Validate() == nil {
			t.Errorf("event %d accepted", i)
		}
	}
	null := c
	null.RemovedChatIDs = nil
	if null.Validate() == nil {
		t.Error("changes arrays are never null")
	}
	var chats WhatsAppChatsResponse
	if err := json.Unmarshal(readFixture(t, "whatsapp_chats_response.json"), &chats); err != nil {
		t.Fatal(err)
	}
	swapped := chats
	swapped.Chats = []WhatsAppChat{chats.Chats[1], chats.Chats[0], chats.Chats[2]}
	short := chats
	short.Chats = chats.Chats[:2]
	for name, bad := range map[string]WhatsAppChatsResponse{"order": swapped, "next_before": short, "null": {Cursor: chats.Cursor}} {
		if bad.Validate() == nil {
			t.Errorf("chats response with a bad %s accepted", name)
		}
	}
	var page WhatsAppMessagesResponse
	if err := json.Unmarshal(readFixture(t, "whatsapp_messages_response.json"), &page); err != nil {
		t.Fatal(err)
	}
	if fe := page.Validate(); fe != nil {
		t.Fatalf("message page: %v", fe)
	}
	var boundary WhatsAppMessagesResponse
	if err := json.Unmarshal(readFixture(t, "whatsapp_history_page.json"), &boundary); err != nil || boundary.Validate() != nil || boundary.HistoryBefore == "" {
		t.Fatal("invalid Fold cursor")
	}
	boundary.NextBefore = boundary.HistoryBefore
	if boundary.Validate() == nil {
		t.Fatal("accepted both paging modes")
	}
	boundary.NextBefore = ""
	boundary.HistoryBefore = "other"
	if boundary.Validate() == nil {
		t.Fatal("accepted history cursor for another row")
	}
	tie := page
	tie.NextBefore = ""
	first := page.Messages[0]
	second := first
	second.MessageID = "wm_00000000000000000000000000000000"
	second.CreatedSeq, second.Version = 119, 119
	tie.Messages = []WhatsAppMessage{second, first}
	if fe := tie.Validate(); fe != nil {
		t.Fatal("arrival order rejected")
	}
	tie.Messages = []WhatsAppMessage{first, second}
	if tie.Validate() == nil {
		t.Fatal("arrival order ignored")
	}
	other := page
	other.Chat.ChatID = testChatTexel
	other.Chat.LastMessage = nil
	if other.Validate() == nil {
		t.Error("a page of another chat's messages")
	}
	var hits WhatsAppSearchResponse
	if err := json.Unmarshal(readFixture(t, "whatsapp_search_response.json"), &hits); err != nil {
		t.Fatal(err)
	}
	hits.Hits = []WhatsAppSearchHit{hits.Hits[1], hits.Hits[0]}
	if hits.Validate() == nil {
		t.Error("a chat hit after a message hit")
	}
	if !containsValue(AllEventTypes, EventWhatsApp) || EventWhatsApp != "whatsapp" {
		t.Error("whatsapp is an event type")
	}
}

func TestWhatsAppReceivedPush(t *testing.T) {
	now := time.Date(2026, 12, 19, 9, 41, 1, 0, time.UTC)
	m := NewWhatsAppReceivedPush(testChatAnna, now)
	d, err := m.FCMData()
	if err != nil {
		t.Fatal(err)
	}
	var fixture map[string]string
	if err := json.Unmarshal(readFixture(t, "push_fcm_whatsapp_received.json"), &fixture); err != nil {
		t.Fatal(err)
	}
	if !reflect.DeepEqual(d, fixture) {
		t.Fatalf("FCM data %v differs from the fixture %v", d, fixture)
	}
	if back, err := ParseFCMData(d); err != nil || back != m {
		t.Fatalf("FCM round trip %+v %v", back, err)
	}
	alert, err := m.APNsAlertPayload()
	if err != nil {
		t.Fatal(err)
	}
	if string(alert) != string(mustCompactAlert(t, readFixture(t, "push_apns_whatsapp_received.json"))) {
		t.Fatalf("APNs alert %s differs from the fixture", alert)
	}
	if back, err := ParseAPNsAlertPayload(alert); err != nil || back.PushMessage != m {
		t.Fatalf("APNs round trip %+v %v", back, err)
	}
	if _, err := m.APNsPayload(); err == nil {
		t.Error("whatsapp.received is never a VoIP push")
	}
	if PushAPNsVoIP.Supports(PushWhatsAppReceived) || !PushFCM.Supports(PushWhatsAppReceived) ||
		!APNsAlertKind(PushWhatsAppReceived) {
		t.Error("whatsapp.received goes over FCM and APNs alerts only")
	}
	h := m.APNsAlertHeaders(testDev1, "nl.digitalpals.link")
	if h["apns-collapse-id"] != "whatsapp.received:"+string(testChatAnna) || h["apns-push-type"] != "alert" {
		t.Errorf("headers %v", h)
	}
	if later := NewWhatsAppReceivedPush(testChatAnna, now.Add(WhatsAppPushInterval)); later.DeliveryID(testDev1) == m.DeliveryID(testDev1) {
		t.Error("a later notice about the chat is a new delivery")
	}
	// Privacy: nothing but the opaque chat id and timing.
	for _, name := range []string{"push_fcm_whatsapp_received.json", "push_apns_whatsapp_received.json"} {
		raw := string(readFixture(t, name))
		for _, leak := range []string{"+31", "Anna", "canal", "@s.whatsapp.net", "phone", "text", "name"} {
			if strings.Contains(raw, leak) {
				t.Errorf("%s carries %q", name, leak)
			}
		}
	}
	bad := []PushMessage{
		{Version: PushPayloadVersion, Kind: PushWhatsAppReceived, ExpiresAt: 1, SentAtMS: 1},
		{Version: PushPayloadVersion, Kind: PushWhatsAppReceived, ChatID: "31612345678@s.whatsapp.net", ExpiresAt: 1, SentAtMS: 1},
		{Version: PushPayloadVersion, Kind: PushWhatsAppReceived, ChatID: testChatAnna, CallID: testCall, ExpiresAt: 1, SentAtMS: 1},
		{Version: PushPayloadVersion, Kind: PushSMSReceived, MessageID: "a1b2c3d4-e5f6-4a7b-8c9d-0e1f2a3b4c5d", ChatID: testChatAnna,
			ExpiresAt: 1, SentAtMS: 1},
	}
	for i, p := range bad {
		if p.Validate() == nil {
			t.Errorf("bad push %d accepted", i)
		}
	}
}

func TestWhatsAppPushRegistrationIsOptIn(t *testing.T) {
	b, err := json.Marshal(PushRegistration{Provider: PushFCM, Token: "t"})
	if err != nil {
		t.Fatal(err)
	}
	if strings.Contains(string(b), "whatsapp") {
		t.Errorf("a registration without WhatsApp alerts says nothing about them: %s", b)
	}
	var r PushRegistration
	if err := json.Unmarshal(readFixture(t, "push_registration_fcm_whatsapp.json"), &r); err != nil || !r.WhatsAppAlerts {
		t.Errorf("registration fixture %+v %v", r, err)
	}
}

func TestWhatsAppRoutes(t *testing.T) {
	for _, p := range WhatsAppPaths {
		if !containsValue(DevicePaths, p) || !strings.HasPrefix(p, "/v1/whatsapp/") {
			t.Errorf("%s is no device WhatsApp path", p)
		}
		// Only opaque ids in paths: never a number, a name or a query.
		rest := p
		for strings.Contains(rest, "{") {
			start, end := strings.Index(rest, "{"), strings.Index(rest, "}")
			switch rest[start+1 : end] {
			case "chat_id", "message_id", "idempotency_key":
			default:
				t.Errorf("%s has parameter %s", p, rest[start+1:end])
			}
			rest = rest[end+1:]
		}
	}
	for _, p := range []string{PathWhatsAppSettings, PathWhatsAppLink, PathWhatsAppUnlink} {
		if !containsValue(WhatsAppHomeLANPaths, p) {
			t.Errorf("account control %s must require home LAN", p)
		}
	}
	for _, p := range WhatsAppHomeLANPaths {
		if !containsValue(WhatsAppPaths, p) {
			t.Errorf("home LAN path %s is not a WhatsApp path", p)
		}
	}
	if got := WhatsAppChatPath(PathWhatsAppChatMessages, testChatAnna); got != "/v1/whatsapp/chats/"+string(testChatAnna)+"/messages" {
		t.Error(got)
	}
	if got := WhatsAppMessagePath(PathWhatsAppMessage, testWAMessage); got != "/v1/whatsapp/messages/"+string(testWAMessage) {
		t.Error(got)
	}
	if got := WhatsAppSendPath("5f0c2d1e-8a7b-4c6d-9e0f-1a2b3c4d5e6f"); got != "/v1/whatsapp/sends/5f0c2d1e-8a7b-4c6d-9e0f-1a2b3c4d5e6f" {
		t.Error(got)
	}
	codes := map[ErrorCode]int{
		ErrWhatsAppUnavailable: 503, ErrWhatsAppNotLinked: 409, ErrWhatsAppAlreadyLinked: 409, ErrWhatsAppPaused: 409,
		ErrWhatsAppCannotSend: 409, ErrWhatsAppNotOnWhatsApp: 422, ErrWhatsAppSendAbandoned: 409,
		ErrWhatsAppResyncRequired: 410,
	}
	for c, status := range codes {
		if !containsValue(AllErrorCodes, c) || c.HTTPStatus() != status {
			t.Errorf("%s: listed %v, status %d", c, containsValue(AllErrorCodes, c), c.HTTPStatus())
		}
	}
	// Error fixtures never name a contact or a text.
	for _, name := range []string{"error_whatsapp_paused.json", "error_whatsapp_send_abandoned.json",
		"error_whatsapp_resync_required.json", "error_whatsapp_not_on_whatsapp.json", "error_whatsapp_unavailable.json"} {
		if raw := string(readFixture(t, name)); strings.Contains(raw, "+31") || strings.Contains(raw, "wc_") {
			t.Errorf("%s names a number or chat", name)
		}
	}
}

func TestWhatsAppLimits(t *testing.T) {
	if WhatsAppSendAckWait >= WhatsAppSendTimeout || WhatsAppTypingRefresh >= WhatsAppTypingTTL ||
		WhatsAppPushInterval >= WhatsAppPushTTL || WhatsAppChangesRetention > WhatsAppRetention ||
		WhatsAppLinkCodeMargin <= 0 || MaxWhatsAppPageLimit > MaxWhatsAppChangesLimit {
		t.Error("WhatsApp timings and limits are out of order")
	}
	if MaxWhatsAppStoredTextChars < MaxWhatsAppTextChars {
		t.Error("Link keeps at least what it may send")
	}
	for name, limits := range map[string][]RateLimit{"send": WhatsAppSendPerDevice, "send global": WhatsAppSendGlobal,
		"lookup": WhatsAppLookupPerDevice, "lookup global": WhatsAppLookupGlobal, "link": WhatsAppLinkPerDevice,
		"search": WhatsAppSearchPerDevice} {
		if len(limits) == 0 {
			t.Errorf("%s has no limit", name)
		}
		for _, l := range limits {
			if l.Count < 1 || l.Window <= 0 {
				t.Errorf("%s: %+v", name, l)
			}
		}
	}
}

// TestWhatsAppBridgeExamples decodes the bridge examples strictly, checks
// them, and runs the bridge's own rules.
func TestWhatsAppBridgeExamples(t *testing.T) {
	examples := map[string]any{
		"send_request.json":         WhatsAppBridgeSend{},
		"send_response.json":        WhatsAppBridgeSent{},
		"send_lookup_request.json":  WhatsAppBridgeSendKey{},
		"messages_request.json":     WhatsAppBridgePage{},
		"changes_request.json":      WhatsAppBridgeChangesRequest{},
		"changes_response.json":     WhatsAppBridgeChanges{},
		"error_send_abandoned.json": ErrorResponse{},
	}
	entries, err := os.ReadDir(whatsAppBridgeDir)
	if err != nil {
		t.Fatal(err)
	}
	if len(entries) != len(examples) {
		t.Errorf("%d bridge examples on disk, %d known", len(entries), len(examples))
	}
	for name, proto := range examples {
		raw, err := os.ReadFile(filepath.Join(whatsAppBridgeDir, name))
		if err != nil {
			t.Fatal(err)
		}
		ptr := reflect.New(reflect.TypeOf(proto))
		dec := json.NewDecoder(bytes.NewReader(raw))
		dec.DisallowUnknownFields()
		if err := dec.Decode(ptr.Interface()); err != nil {
			t.Fatalf("%s: %v", name, err)
		}
		again, _ := json.Marshal(ptr.Interface())
		var want, got any
		_ = json.Unmarshal(raw, &want)
		_ = json.Unmarshal(again, &got)
		if !reflect.DeepEqual(want, got) {
			t.Errorf("%s does not round-trip: %s", name, again)
		}
		var fe *FieldError
		switch x := ptr.Elem().Interface().(type) {
		case WhatsAppBridgeSend:
			fe = x.Validate()
		case WhatsAppBridgeSent:
			fe = x.Message.Validate()
		case WhatsAppBridgeSendKey:
			fe = x.Validate()
		case WhatsAppBridgePage:
			fe = x.Validate()
		case WhatsAppBridgeChangesRequest:
			fe = x.Validate()
		case WhatsAppBridgeChanges:
			fe = x.Validate()
		}
		if fe != nil {
			t.Errorf("%s invalid: %v", name, fe)
		}
	}

	for _, op := range AllWhatsAppBridgeOps {
		if back, ok := ParseWhatsAppBridgePath(op.Path()); !ok || back != op {
			t.Errorf("op %s does not round-trip", op)
		}
	}
	for _, bad := range []string{"/bridge/v1/", "/bridge/v1/qr", "/v1/status", "/bridge/v1/send-test", "/bridge/v2/status"} {
		if _, ok := ParseWhatsAppBridgePath(bad); ok {
			t.Errorf("%s is a bridge op", bad)
		}
	}

	send := WhatsAppBridgeSend{DeviceID: testDev1, DeviceName: "iPhone Duo", IdempotencyKey: "5f0c2d1e-8a7b-4c6d-9e0f-1a2b3c4d5e6f",
		SendWhatsAppRequest: SendWhatsAppRequest{To: "06 1234 5678", Text: "Hi"}}
	if send.Validate() == nil {
		t.Error("the bridge takes the number in E.164 only")
	}
	send.To, send.Text = "+31612345678", "Hi\r\n"
	if send.Validate() == nil {
		t.Error("the bridge takes the text as it will be sent")
	}
	send.Text = "Hi\n"
	if fe := send.Validate(); fe != nil {
		t.Error(fe)
	}
	send.IdempotencyKey = strings.ToUpper(send.IdempotencyKey)
	if send.Validate() == nil {
		t.Error("an uppercase key")
	}

	lookup := WhatsAppBridgeLookup{DeviceID: testDev1, To: send.To}
	if lookup.Validate() != nil {
		t.Fatal("canonical lookup should be accepted")
	}
	for _, invalid := range []WhatsAppBridgeLookup{{To: send.To}, {DeviceID: testDev1, To: "06 1234 5678"}} {
		if invalid.Validate() == nil {
			t.Error("lookup without an authenticated device or a canonical number")
		}
	}

	var c WhatsAppBridgeChanges
	raw, _ := os.ReadFile(filepath.Join(whatsAppBridgeDir, "changes_response.json"))
	if err := json.Unmarshal(raw, &c); err != nil {
		t.Fatal(err)
	}
	c.Notify = append(c.Notify, "wm_0f5e4d3c2b1a09988776655aa4433221")
	if fe := c.Validate(); fe == nil || fe.Field != "notify" {
		t.Error("notify names only inbound messages of the answer")
	}
	for _, bad := range []WhatsAppBridgeChangesRequest{{Limit: 0}, {Limit: 501}, {Limit: 1, WaitMS: WhatsAppBridgeMaxWaitMS + 1},
		{Limit: 1, Since: "x"}, {Limit: 1, Live: -1}} {
		if bad.Validate() == nil {
			t.Errorf("changes request %+v accepted", bad)
		}
	}
	if (WhatsAppBridgePage{Limit: 50}).Validate() != nil || (WhatsAppBridgePage{Limit: 50, ChatID: "x"}).Validate() == nil {
		t.Error("bridge pages")
	}
}

func TestWhatsAppPhotoLimitsAndCaption(t *testing.T) {
	var photoReq SendWhatsAppPhotoRequest
	if json.Unmarshal([]byte(`{"jpeg":[1,2,3]}`), &photoReq) == nil {
		t.Error("JPEG must be base64")
	}

	var photo WhatsAppPhoto
	if json.Unmarshal(readFixture(t, "whatsapp_photo.json"), &photo) != nil || ValidateWhatsAppPhoto(photo.JPEG) != nil {
		t.Fatal("missing JPEG")
	}
	req := SendWhatsAppRequest{ChatID: testChatAnna, JPEG: photo.JPEG}
	if _, text, fe := req.Validate(); fe != nil || text != "" {
		t.Fatal("a caption is optional")
	}
	req.Text = "A\r\nB"
	if _, text, fe := req.Validate(); fe != nil || text != "A\nB" {
		t.Fatal("caption not normalized")
	}
	req.ChatID, req.To = "", "+31612345678"
	if _, _, fe := req.Validate(); fe == nil {
		t.Fatal("photo send to a number")
	}
	req.ChatID, req.To = testChatAnna, ""
	req.Text = strings.Repeat("x", MaxWhatsAppTextChars+1)
	if _, _, fe := req.Validate(); fe == nil {
		t.Fatal("long caption")
	}
	for _, invalid := range [][]byte{nil, {}, []byte("not jpeg"), append(bytes.Clone(photo.JPEG), make([]byte, MaxWhatsAppPhotoBytes)...)} {
		if ValidateWhatsAppPhoto(invalid) == nil {
			t.Fatal("invalid photo")
		}
	}
	// Check dimensions from the header before allocating pixels.
	for _, size := range [][2]int{{4097, 16}, {16, 4097}, {4000, 3001}} {
		b := bytes.Clone(photo.JPEG)
		i := bytes.Index(b, []byte{0xff, 0xc0})
		if i < 0 {
			t.Fatal("missing frame header")
		}
		b[i+5], b[i+6] = byte(size[0]>>8), byte(size[0])
		b[i+7], b[i+8] = byte(size[1]>>8), byte(size[1])
		if ValidateWhatsAppPhoto(b) == nil {
			t.Error("oversized image accepted")
		}
	}
	if base64.StdEncoding.EncodedLen(MaxWhatsAppPhotoBytes)+MaxWhatsAppTextChars*6+1024 > MaxWhatsAppPhotoBodyBytes {
		t.Fatal("photo body cap too low")
	}
}
