package push

import (
	"net/http"
	"time"
)

// newKeepWarmClient is the APNs and FCM senders' default HTTP client. Its
// own transport keeps the HTTP/2 connection to Apple or Google open while
// idle (no idle timeout) and pings it after 30 s without a frame, closing it
// when no answer comes within 10 s. The first push after a quiet hour then
// reuses a live connection instead of paying a new TCP and TLS handshake,
// and a dead connection is noticed before a push needs it.
func newKeepWarmClient() *http.Client {
	tr := http.DefaultTransport.(*http.Transport).Clone()
	tr.IdleConnTimeout = 0
	tr.ForceAttemptHTTP2 = true
	tr.HTTP2 = &http.HTTP2Config{
		SendPingTimeout: 30 * time.Second,
		PingTimeout:     10 * time.Second,
	}
	return &http.Client{Timeout: 8 * time.Second, Transport: tr}
}
