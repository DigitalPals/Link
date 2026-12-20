package gateway

import (
	"errors"
	"io"
	"log/slog"
	"net/http"
	"os"
	"strconv"
	"time"

	client "github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/apprelease"
	c "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
)

// Releases is Link Gateway's published release (apprelease.NewGateway),
// apart from the Link app's.
type Releases interface {
	Current() (client.AndroidAppRelease, error)
	Open() (*os.File, client.AndroidAppRelease, error)
}

// Releases sets where Gateway updates come from. Until it is set, or while
// nothing is published, the paired Pixel hears 404.
func (s *Slot) Releases(r Releases) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.releases = r
}

// The APK download's pace: each chunk must leave within chunkTimeout and the
// whole download within transferTimeout. Variables for tests.
var (
	chunkBytes      = 256 << 10
	chunkTimeout    = 30 * time.Second
	transferTimeout = 15 * time.Minute
)

func releasePath(path string) bool { return path == c.ReleasePath || path == c.ReleaseAPKPath }

// releaseOwner checks a release request like a poll: the confirmed
// pairing's credential and binding, the trial's old pairing included. It
// returns the pairing it proved and where releases come from.
func (s *Slot) releaseOwner(bearer, binding c.Token) (int, record, Releases) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.failed {
		return http.StatusServiceUnavailable, record{}, nil
	}
	if s.phase() != c.Paired || !equal(digest(bearer), s.pair.Credential) || !equal(digest(binding), s.pair.Binding) {
		return http.StatusUnauthorized, record{}, nil
	}
	if s.releases == nil {
		return http.StatusNotFound, record{}, nil
	}
	return http.StatusOK, s.pair, s.releases
}

// stillOwner reports whether the pairing that started a download still
// holds the slot.
func (s *Slot) stillOwner(pair record) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	return !s.failed && s.phase() == c.Paired && s.pair.same(pair)
}

// release is POST /gateway/v1/release: the published Gateway release. It
// never touches the challenge, readiness, switches or routes.
func (s *Slot) release(bearer c.Token, raw []byte, valid bool) (int, []byte) {
	poll, err := c.Decode[c.Poll](raw)
	if !valid || err != nil {
		return http.StatusBadRequest, nil
	}
	status, _, src := s.releaseOwner(bearer, poll.Binding)
	if status != http.StatusOK {
		return status, nil
	}
	rel, err := src.Current()
	if errors.Is(err, apprelease.ErrNotPublished) {
		return http.StatusNotFound, nil
	}
	if err != nil {
		slog.Error("gateway release unreadable", "error", err)
		return http.StatusServiceUnavailable, nil
	}
	out, err := c.Encode(apprelease.Wire(rel))
	if err != nil {
		slog.Error("gateway release unreadable", "error", "not a valid Gateway release")
		return http.StatusServiceUnavailable, nil
	}
	return http.StatusOK, out
}

// serveRelease is POST /gateway/v1/release/apk: the APK of the release the
// Pixel checked, streamed with an exact Content-Length. The caller set
// Cache-Control: no-store and Content-Length: 0 for an empty answer. One
// download at a time; the pairing's removal or a failed slot ends it short,
// so the Pixel discards it.
func (s *Slot) serveRelease(w http.ResponseWriter, bearer c.Token, raw []byte, valid bool) {
	d, err := c.Decode[c.Download](raw)
	if !valid || err != nil {
		w.WriteHeader(http.StatusBadRequest)
		return
	}
	status, pair, src := s.releaseOwner(bearer, d.Binding)
	if status != http.StatusOK {
		w.WriteHeader(status)
		return
	}
	if !s.fetching.CompareAndSwap(false, true) {
		w.WriteHeader(http.StatusTooManyRequests)
		return
	}
	defer s.fetching.Store(false)
	f, rel, err := src.Open()
	if errors.Is(err, apprelease.ErrNotPublished) {
		w.WriteHeader(http.StatusNotFound)
		return
	}
	if err != nil {
		slog.Error("gateway apk unreadable", "error", err)
		w.WriteHeader(http.StatusServiceUnavailable)
		return
	}
	defer f.Close()
	if !apprelease.Wire(rel).Valid() {
		slog.Error("gateway apk unreadable", "error", "not a valid Gateway release")
		w.WriteHeader(http.StatusServiceUnavailable)
		return
	}
	if rel.SHA256 != d.SHA256 {
		w.WriteHeader(http.StatusConflict) // Published since the Pixel checked: check again.
		return
	}
	// The listener's five-second write timeout is for small answers.
	rc := http.NewResponseController(w)
	end := time.Now().Add(transferTimeout)
	pace := func() bool {
		deadline := time.Now().Add(chunkTimeout)
		if deadline.After(end) {
			deadline = end
		}
		return rc.SetWriteDeadline(deadline) == nil
	}
	if !pace() {
		w.WriteHeader(http.StatusServiceUnavailable) // Still the empty answer's headers.
		return
	}
	h := w.Header()
	h.Set("Content-Type", c.APKContentType)
	h.Set("Content-Length", strconv.FormatInt(rel.SizeBytes, 10))
	w.WriteHeader(http.StatusOK)
	buf := make([]byte, chunkBytes)
	for sent := int64(0); sent < rel.SizeBytes; {
		// A removed pairing or a failed slot gets no more bytes.
		if !s.stillOwner(pair) || !pace() {
			return
		}
		n, err := io.ReadFull(f, buf[:min(int64(len(buf)), rel.SizeBytes-sent)])
		if err != nil {
			return // The connection closes short of Content-Length.
		}
		if _, err := w.Write(buf[:n]); err != nil {
			return
		}
		sent += int64(n)
	}
}
