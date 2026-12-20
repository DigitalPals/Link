package ari

import (
	"bufio"
	"context"
	"crypto/sha1"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestNewHTTPClientEnforcesLoopbackOnly(t *testing.T) {
	bad := []string{
		"http://10.42.0.40:8088",
		"http://192.168.1.1:8088",
		"http://example.com:8088",
		"https://127.0.0.1:8088",
	}
	for _, u := range bad {
		if _, err := NewHTTPClient(Config{BaseURL: u, Username: "u", Password: "p", App: "link"}); err == nil {
			t.Errorf("expected rejection of non-loopback/non-http ARI URL %q", u)
		}
	}
	for _, u := range []string{"http://127.0.0.1:8088", "http://localhost:8088", "http://[::1]:8088"} {
		if _, err := NewHTTPClient(Config{BaseURL: u, Username: "u", Password: "p", App: "link"}); err != nil {
			t.Errorf("expected loopback ARI URL %q to be accepted: %v", u, err)
		}
	}
}

func TestSIPDialog(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != "GET" || r.URL.Path != "/ari/channels/trunk/variable" || r.URL.Query().Get("variable") != "CHANNEL(pjsip,call-id)" {
			t.Error("wrong dialog query")
		}
		_, _ = w.Write([]byte(`{"value":"sample@asterisk"}`))
	}))
	defer srv.Close()
	c, err := NewHTTPClient(Config{BaseURL: srv.URL, Username: "u", Password: "p", App: "link"})
	if err != nil {
		t.Fatal(err)
	}
	if got, err := c.SIPDialog(context.Background(), "trunk"); err != nil || got != "sample@asterisk" {
		t.Fatal("missing SIP dialog", err)
	}
}

func TestHTTPClientRESTAndWebSocket(t *testing.T) {
	var mu sync.Mutex
	var calls []string
	const readFormat = "CHANNEL(audioreadformat)"
	const writeFormat = "CHANNEL(audiowriteformat)"
	const callerID = "+31620123456"

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		user, pass, ok := r.BasicAuth()
		if !ok || user != "ariuser" || pass != "aripass" {
			http.Error(w, "unauthorized", http.StatusUnauthorized)
			return
		}
		if r.URL.Path == "/ari/events" {
			// RFC 6455 server upgrade + send one StasisStart text frame + close.
			hj, ok := w.(http.Hijacker)
			if !ok {
				t.Error("hijacker unsupported")
				return
			}
			key := r.Header.Get("Sec-WebSocket-Key")
			sum := sha1.Sum([]byte(key + wsGUID))
			accept := base64.StdEncoding.EncodeToString(sum[:])

			conn, buf, err := hj.Hijack()
			if err != nil {
				return
			}
			defer conn.Close()

			_, _ = buf.WriteString("HTTP/1.1 101 Switching Protocols\r\n" +
				"Upgrade: websocket\r\n" +
				"Connection: Upgrade\r\n" +
				"Sec-WebSocket-Accept: " + accept + "\r\n\r\n")
			_ = buf.Flush()

			evJSON := `{"type":"StasisStart","application":"link","channel":{"id":"ch-1","name":"PJSIP/pixel-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-0001","caller":{"number":"+31612345678"}}}`
			writeServerWSFrame(buf, 0x1, []byte(evJSON))
			writeServerWSFrame(buf, 0x8, nil)
			return
		}

		mu.Lock()
		calls = append(calls, r.Method+" "+r.URL.RequestURI())
		mu.Unlock()

		switch {
		case r.Method == http.MethodPost && r.URL.Path == "/ari/channels/ch-1/ring":
			w.WriteHeader(http.StatusNoContent)
		case r.Method == http.MethodPost && r.URL.Path == "/ari/channels/ch-1/answer":
			w.WriteHeader(http.StatusNoContent)
		case r.Method == http.MethodDelete && r.URL.Path == "/ari/channels/ch-1":
			w.WriteHeader(http.StatusNoContent)
		case r.Method == http.MethodPost && r.URL.Path == "/ari/bridges":
			_ = json.NewEncoder(w).Encode(Bridge{ID: "br-1", BridgeType: "mixing"})
		case r.Method == http.MethodPost && r.URL.Path == "/ari/bridges/br-1/addChannel":
			w.WriteHeader(http.StatusNoContent)
		case r.Method == http.MethodGet && r.URL.Path == "/ari/bridges/br-1":
			_ = json.NewEncoder(w).Encode(Bridge{ID: "br-1", Technology: "native_rtp", Channels: []string{"ch-1", "ch-2"}})
		case r.Method == http.MethodDelete && r.URL.Path == "/ari/bridges/br-1":
			w.WriteHeader(http.StatusNoContent)
		case r.Method == http.MethodPost && r.URL.Path == "/ari/channels":
			if got := r.URL.Query().Get("callerId"); got != callerID {
				t.Errorf("originate callerId = %q, want %q", got, callerID)
			}
			if got := r.URL.Query().Get("formats"); got != "g722,alaw" {
				t.Errorf("originate formats = %q, want g722,alaw", got)
			}
			_ = json.NewEncoder(w).Encode(Channel{ID: r.URL.Query().Get("channelId"), Name: "PJSIP/pixel-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-out"})
		case r.Method == http.MethodGet && r.URL.Path == "/ari/channels/ch-1/variables":
			if got := r.URL.Query().Get("variables"); got != readFormat+","+writeFormat {
				t.Errorf("channel variables = %q, want the read and write formats", got)
			}
			_, _ = w.Write([]byte(`{"variables":{"CHANNEL(audioreadformat)":"g722","CHANNEL(audiowriteformat)":"g722"}}`))
		case r.Method == http.MethodPut && r.URL.Path == "/ari/asterisk/modules/res_pjsip.so":
			w.WriteHeader(http.StatusNoContent)
		default:
			http.NotFound(w, r)
		}
	}))
	defer srv.Close()

	cli, err := NewHTTPClient(Config{
		BaseURL:  srv.URL,
		Username: "ariuser",
		Password: "aripass",
		App:      "link",
	})
	if err != nil {
		t.Fatal(err)
	}

	ctx := context.Background()
	if err := cli.RingChannel(ctx, "ch-1"); err != nil {
		t.Fatal(err)
	}
	if err := cli.AnswerChannel(ctx, "ch-1"); err != nil {
		t.Fatal(err)
	}
	br, err := cli.CreateBridge(ctx, "mixing")
	if err != nil || br.ID != "br-1" {
		t.Fatalf("CreateBridge: %v, %+v", err, br)
	}
	if err := cli.AddChannelsToBridge(ctx, br.ID, "ch-1", "ch-2"); err != nil {
		t.Fatal(err)
	}
	br, err = cli.GetBridge(ctx, br.ID)
	if err != nil || br.Technology != "native_rtp" || len(br.Channels) != 2 {
		t.Fatalf("GetBridge: %v, %+v", err, br)
	}
	vars, err := cli.GetChannelVariables(ctx, "ch-1", readFormat, writeFormat)
	if err != nil || vars[readFormat] != "g722" || vars[writeFormat] != "g722" {
		t.Fatalf("GetChannelVariables: %v, %v", err, vars)
	}
	if err := cli.DestroyBridge(ctx, br.ID); err != nil {
		t.Fatal(err)
	}
	if err := cli.HangupChannel(ctx, "ch-1", 19); err != nil {
		t.Fatal(err)
	}
	ch, err := cli.OriginateChannel(ctx, OriginateParams{
		Endpoint:  "PJSIP/+31612345678@pixel-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
		CallerID:  callerID,
		ChannelID: "out-1",
		App:       "link",
		AppArgs:   "outbound,call-1",
		Timeout:   60,
		Formats:   []string{"g722", "alaw"},
	})
	if err != nil || ch.ID != "out-1" {
		t.Fatalf("OriginateChannel: %v, %+v", err, ch)
	}
	if err := cli.ReloadModule(ctx, "res_pjsip.so"); err != nil {
		t.Fatal(err)
	}

	// Verify WebSocket event reception.
	evCh := make(chan Event, 1)
	wsCtx, cancel := context.WithTimeout(ctx, 3*time.Second)
	defer cancel()
	go cli.RunEvents(wsCtx, EventCallbacks{
		OnEvent: func(_ context.Context, ev Event) {
			select {
			case evCh <- ev:
				cancel()
			default:
			}
		},
	})

	select {
	case ev := <-evCh:
		if ev.Type != "StasisStart" || ev.Channel == nil || ev.Channel.ID != "ch-1" {
			t.Fatalf("unexpected ws event: %+v", ev)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("timed out waiting for ARI WebSocket event")
	}

	mu.Lock()
	defer mu.Unlock()
	joined := strings.Join(calls, "\n")
	if !strings.Contains(joined, "DELETE /ari/channels/ch-1?reason_code=19") {
		t.Fatalf("missing hangup cause in REST calls:\n%s", joined)
	}
}

func TestOriginateErrorsNeverLeakPhoneNumbers(t *testing.T) {
	// 1. Connection refused (*url.Error) must NOT contain the endpoint/number from the query string.
	closedSrv := httptest.NewServer(http.HandlerFunc(func(http.ResponseWriter, *http.Request) {}))
	closedURL := closedSrv.URL
	closedSrv.Close()

	cli1, err := NewHTTPClient(Config{BaseURL: closedURL, Username: "u", Password: "p", App: "link"})
	if err != nil {
		t.Fatal(err)
	}
	_, err = cli1.OriginateChannel(context.Background(), OriginateParams{
		Endpoint:  "PJSIP/+31612345678@pixel-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
		ChannelID: "out-leak-1",
		App:       "link",
		Timeout:   60,
	})
	if err == nil {
		t.Fatal("expected connection error on closed server")
	}
	for _, leak := range []string{"+31612345678", "612345678", "endpoint="} {
		if strings.Contains(err.Error(), leak) {
			t.Fatalf("ARI transport error leaked %q: %v", leak, err)
		}
	}

	// 2. Non-2xx response echoing the dialed endpoint in the body must NOT leak it.
	errSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.WriteHeader(http.StatusInternalServerError)
		_, _ = w.Write([]byte(`{"message":"Allocation failed for PJSIP/+31612345678@pixel-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}`))
	}))
	defer errSrv.Close()

	cli2, err := NewHTTPClient(Config{BaseURL: errSrv.URL, Username: "u", Password: "p", App: "link"})
	if err != nil {
		t.Fatal(err)
	}
	_, err = cli2.OriginateChannel(context.Background(), OriginateParams{
		Endpoint:  "PJSIP/+31612345678@pixel-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
		ChannelID: "out-leak-2",
		App:       "link",
		Timeout:   60,
	})
	if err == nil {
		t.Fatal("expected 500 error")
	}
	for _, leak := range []string{"+31612345678", "612345678", "pixel-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"} {
		if strings.Contains(err.Error(), leak) {
			t.Fatalf("ARI status error leaked %q: %v", leak, err)
		}
	}
}

func writeServerWSFrame(bw *bufio.ReadWriter, opcode byte, payload []byte) {
	var hdr []byte
	hdr = append(hdr, 0x80|opcode)
	n := len(payload)
	switch {
	case n < 126:
		hdr = append(hdr, byte(n))
	case n <= 0xffff:
		hdr = append(hdr, 126, byte(n>>8), byte(n))
	default:
		var ext [8]byte
		binary.BigEndian.PutUint64(ext[:], uint64(n))
		hdr = append(hdr, 127)
		hdr = append(hdr, ext[:]...)
	}
	_, _ = bw.Write(hdr)
	_, _ = bw.Write(payload)
	_ = bw.Flush()
}

// TestNotInStasis: 422 (a channel not yet in Stasis) can be told apart
// from other refusals, and the error text stays "status <code>".
func TestNotInStasis(t *testing.T) {
	code := http.StatusUnprocessableEntity
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.WriteHeader(code)
		_, _ = w.Write([]byte(`{"message":"Channel not in Stasis application"}`))
	}))
	defer srv.Close()
	cli, err := NewHTTPClient(Config{BaseURL: srv.URL, Username: "u", Password: "p", App: "link"})
	if err != nil {
		t.Fatal(err)
	}
	err = cli.AddChannelsToBridge(context.Background(), "br-1", "media-1")
	if !IsNotInStasis(err) || err.Error() != "ari POST /ari/bridges/br-1/addChannel: status 422" {
		t.Fatalf("422: %v", err)
	}
	code = http.StatusInternalServerError
	if err := cli.AddChannelsToBridge(context.Background(), "br-1", "media-1"); err == nil || IsNotInStasis(err) {
		t.Fatalf("500: %v", err)
	}
	if IsNotInStasis(ErrNotFound) || IsNotInStasis(nil) {
		t.Fatal("not found or nil read as 422")
	}
}
