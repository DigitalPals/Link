package gateway

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"os"
	"path/filepath"
	"slices"
	"syscall"
	"time"

	client "github.com/DigitalPals/link/server/callsvc/contract"
	c "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
)

const (
	timingFileName      = "timing.json"
	timingTempPattern   = ".timing-*"
	timingSchemaVersion = 1
	// maxTimingFileBytes caps the private timing file on read and write.
	// Leave room for all optional fields while still bounding disk reads.
	maxTimingFileBytes = 128 * 1024
)

const (
	persistErrNone uint8 = iota
	persistErrSave
	persistErrPurge
)

var (
	errTimingDirNotPrivate = errors.New("gateway timing directory is not private")
	errTimingFileInvalid   = errors.New("gateway timing file is invalid")
	errTimingFileTooLarge  = errors.New("gateway timing file exceeds size limit")
)

// persistedTimingFile is the versioned on-disk representation of timingLog in
// private timing.json. It carries only privacy-safe fixed words, booleans,
// whole-second UTC timestamps, counts and durations: never identifiers,
// secrets, audio or monotonic boot-clock timestamps.
type persistedTimingFile struct {
	Version        int                   `json:"version"`
	PixelReporting bool                  `json:"pixel_reporting,omitempty"`
	Calls          []persistedTimingCall `json:"calls"`
}

type persistedTimingCall struct {
	At                 time.Time       `json:"at"`
	Direction          c.CallDir       `json:"direction"`
	Link               *LinkCallTiming `json:"link,omitempty"`
	Pixel              *c.CallReport   `json:"pixel,omitempty"`
	MatchDeltaMs       *int64          `json:"match_delta_ms,omitempty"`
	MatchUncertaintyMs *int64          `json:"match_uncertainty_ms,omitempty"`
}

type timingWrite struct {
	gen   uint64
	purge bool
	data  []byte
}

type timingStore struct {
	dirPath  string
	path     string
	saveFn   func([]byte) error // test seam; nil uses atomic file save
	removeFn func() error       // test seam; nil uses file remove + dir sync
}

func newTimingStore(dirPath string) *timingStore {
	return &timingStore{
		dirPath: dirPath,
		path:    filepath.Join(dirPath, timingFileName),
	}
}

func (st *timingStore) save(data []byte) error {
	if st.saveFn != nil {
		return st.saveFn(data)
	}
	if checkPrivate(st.dirPath, true) != "" {
		return errTimingDirNotPrivate
	}
	return persistTimingBytes(st.dirPath, st.path, data)
}

func (st *timingStore) purge() error {
	if st.removeFn != nil {
		return st.removeFn()
	}
	err := os.Remove(st.path)
	if os.IsNotExist(err) {
		return nil
	}
	if err != nil {
		return err
	}
	return syncDir(st.dirPath)
}

func persistTimingBytes(dirPath, path string, data []byte) error {
	return persistPrivateBytes(dirPath, path, timingTempPattern, data)
}

// syncDir opens dirPath freshly so timing persistence never races with
// listenerState.close closing the shared directory file descriptor.
func syncDir(dirPath string) error {
	d, err := os.Open(dirPath)
	if err != nil {
		return err
	}
	err = d.Sync()
	if closeErr := d.Close(); err == nil {
		err = closeErr
	}
	return err
}

// Bind each snapshot to the same two values as record.same. A failed
// purge or a partial backup restore must never move history to a different
// pairing. Only the tag over this particular snapshot goes on disk.
type timingEnvelope struct {
	Snapshot json.RawMessage `json:"snapshot"`
	Tag      string          `json:"tag"`
}

func (r record) timingTag(snapshot []byte) string {
	h := hmac.New(sha256.New, r.Credential[:])
	h.Write([]byte("link-gateway-timing-v1"))
	h.Write(r.Binding[:])
	h.Write(snapshot)
	return hex.EncodeToString(h.Sum(nil))
}

func (r record) wrapTiming(snapshot []byte) ([]byte, error) {
	return json.Marshal(timingEnvelope{Snapshot: snapshot, Tag: r.timingTag(snapshot)})
}

func (r record) readTiming(raw []byte) ([]*timingEntry, bool, error) {
	var envelope timingEnvelope
	if json.Unmarshal(raw, &envelope) != nil || !hmac.Equal([]byte(envelope.Tag), []byte(r.timingTag(envelope.Snapshot))) {
		return nil, false, errTimingFileInvalid
	}
	return decodeTimingSnapshot(envelope.Snapshot)
}

func (st *timingStore) load(pair record) ([]*timingEntry, bool, bool, error) {
	if _, err := os.Lstat(st.path); os.IsNotExist(err) {
		return nil, false, false, nil
	}
	if checkPrivate(st.path, false) != "" {
		return nil, false, true, errTimingFileInvalid
	}
	f, err := os.OpenFile(st.path, os.O_RDONLY|syscall.O_NOFOLLOW, 0)
	if err != nil {
		if os.IsNotExist(err) {
			return nil, false, false, nil
		}
		return nil, false, true, err
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil {
		return nil, false, true, err
	}
	if !info.Mode().IsRegular() || info.Sys().(*syscall.Stat_t).Uid != uint32(os.Geteuid()) || info.Mode().Perm()&0077 != 0 {
		return nil, false, true, errTimingFileInvalid
	}
	raw, err := io.ReadAll(io.LimitReader(f, maxTimingFileBytes+1))
	if err != nil {
		return nil, false, true, err
	}
	if len(raw) > maxTimingFileBytes {
		return nil, false, true, errTimingFileTooLarge
	}
	entries, pixelReporting, err := pair.readTiming(raw)
	if err != nil {
		return nil, false, true, err
	}
	return entries, pixelReporting, true, nil
}

func (r record) encodeTimingSnapshot(entries []*timingEntry, pixelReporting bool) ([]byte, error) {
	if len(entries) > timingHistory {
		entries = entries[len(entries)-timingHistory:]
	}
	file := persistedTimingFile{
		Version:        timingSchemaVersion,
		PixelReporting: pixelReporting,
		Calls:          make([]persistedTimingCall, 0, len(entries)),
	}
	for _, e := range entries {
		if e == nil || (e.link == nil && e.pixel == nil) {
			continue
		}
		item := persistedTimingCall{
			At:        e.at.UTC().Truncate(time.Second),
			Direction: e.direction,
		}
		if e.link != nil {
			lk := cloneLinkTiming(*e.link)
			lk.EndedElapsed = 0 // Never persist monotonic boot-clock timestamps.
			if !lk.EndedAt.IsZero() {
				lk.EndedAt = lk.EndedAt.UTC().Truncate(time.Second)
			}
			if lk.Direction != e.direction || !validLinkTiming(lk) {
				return nil, errTimingFileInvalid
			}
			item.Link = lk
		}
		if e.pixel != nil {
			px := cloneCallReport(*e.pixel)
			if px.Dir != e.direction || !px.Valid() {
				return nil, errTimingFileInvalid
			}
			item.Pixel = px
			u := max(e.pixelUncertainty.Milliseconds(), 0)
			item.MatchUncertaintyMs = &u
		}
		if e.link != nil && e.pixel != nil && e.matchDeltaMs != nil {
			item.MatchDeltaMs = cloneInt64Ptr(e.matchDeltaMs)
		}
		file.Calls = append(file.Calls, item)
	}
	snapshot, err := json.Marshal(file)
	if err != nil {
		return nil, err
	}
	data, err := r.wrapTiming(snapshot)
	if err != nil {
		return nil, err
	}
	if len(data) > maxTimingFileBytes {
		return nil, errTimingFileTooLarge
	}
	return data, nil
}

func decodeTimingSnapshot(raw []byte) ([]*timingEntry, bool, error) {
	var file persistedTimingFile
	// Standard json.Unmarshal ignores unknown optional fields so a rollback across
	// versions that added new typed LinkCallTiming fields still loads cleanly.
	if err := json.Unmarshal(raw, &file); err != nil {
		return nil, false, errTimingFileInvalid
	}
	if file.Version != timingSchemaVersion || len(file.Calls) > timingHistory {
		return nil, false, errTimingFileInvalid
	}
	entries := make([]*timingEntry, 0, len(file.Calls))
	anyPixel := false
	for _, call := range file.Calls {
		if call.At.IsZero() || (call.Direction != c.CallDirIn && call.Direction != c.CallDirOut) {
			return nil, false, errTimingFileInvalid
		}
		if call.Link == nil && call.Pixel == nil {
			return nil, false, errTimingFileInvalid
		}
		entry := &timingEntry{
			at:        call.At.UTC().Truncate(time.Second),
			direction: call.Direction,
			liveClock: false, // Restored entries never match against the new boot clock.
		}
		if call.Link != nil {
			if call.Link.Direction != call.Direction || !validLinkTiming(call.Link) {
				return nil, false, errTimingFileInvalid
			}
			lk := cloneLinkTiming(*call.Link)
			lk.EndedElapsed = 0
			if !lk.EndedAt.IsZero() {
				lk.EndedAt = lk.EndedAt.UTC().Truncate(time.Second)
			}
			entry.link = lk
		}
		if call.Pixel != nil {
			if call.Pixel.Dir != call.Direction || !call.Pixel.Valid() {
				return nil, false, errTimingFileInvalid
			}
			entry.pixel = cloneCallReport(*call.Pixel)
			anyPixel = true
			if call.MatchUncertaintyMs != nil {
				if *call.MatchUncertaintyMs < 0 || *call.MatchUncertaintyMs > c.MaxCallAgoMs {
					return nil, false, errTimingFileInvalid
				}
				entry.pixelUncertainty = time.Duration(*call.MatchUncertaintyMs) * time.Millisecond
			}
		} else if call.MatchUncertaintyMs != nil {
			return nil, false, errTimingFileInvalid
		}
		if call.MatchDeltaMs != nil {
			if entry.link == nil || entry.pixel == nil || *call.MatchDeltaMs < -c.MaxCallMs || *call.MatchDeltaMs > c.MaxCallMs {
				return nil, false, errTimingFileInvalid
			}
			entry.matchDeltaMs = cloneInt64Ptr(call.MatchDeltaMs)
		}
		entries = append(entries, entry)
	}
	return entries, file.PixelReporting || anyPixel, nil
}

// validLinkTiming checks that a LinkCallTiming holds only bounded, privacy-safe
// fixed words, counts and durations. Extend this validator alongside
// cloneLinkTiming whenever new typed fields (such as handset summaries or fixed
// technical termination reasons) are added to LinkCallTiming.
func validLinkTiming(lk *LinkCallTiming) bool {
	if lk == nil || (lk.Direction != c.CallDirIn && lk.Direction != c.CallDirOut) {
		return false
	}
	if lk.EndReason != "" && !slices.Contains(client.AllEndReasons, client.EndReason(lk.EndReason)) {
		return false
	}
	switch lk.Termination {
	case "", "normal", "gateway", "server_restart", "network", "audio", "unknown":
	default:
		return false
	}
	if h := lk.Handset; h != nil && !h.valid() {
		return false
	}
	if lk.DurationMs < 0 || lk.DurationMs > c.MaxCallMs {
		return false
	}
	optMs := func(v *int64) bool { return v == nil || (*v >= 0 && *v <= c.MaxCallMs) }
	for _, stage := range []*int64{
		lk.StateMs, lk.PushQueueMs, lk.ARIRingMs, lk.PushFirstMs, lk.PushAllMs,
		lk.AnswerClaimMs, lk.JoinMs, lk.BridgedMs, lk.MediaWaitMs, lk.AnswerToJoinMs, lk.JoinToBridgeMs,
		lk.AnswerToBridgeMs, lk.OriginateMs, lk.TrunkAnswerMs,
	} {
		if !optMs(stage) {
			return false
		}
	}
	for _, count := range []int{lk.PushTargets, lk.PushSent, lk.PushFailed, lk.PushAttempts} {
		if count < 0 || int64(count) > c.MaxAudioCount {
			return false
		}
	}
	return true
}

// initTimingStore attaches private persistence to the slot at startup.
// Normal paired startups restore prior timing history; unpaired or retired
// legacy startups purge any leftover file. Diagnostic errors never fail startup.
func (s *Slot) initTimingStore(dirPath string) {
	st := newTimingStore(dirPath)
	s.timing.store = st
	if s.pair == (record{}) || s.pair.Supervised {
		if err := st.purge(); err != nil {
			s.timing.logger().Warn("gateway timing history could not be removed")
		}
		return
	}
	entries, pixelReporting, exists, err := st.load(s.pair)
	if err != nil {
		s.timing.logger().Warn("gateway timing history invalid; starting empty")
		return
	}
	if !exists {
		return
	}
	s.timing.entries = entries
	s.timing.pixelReporting = pixelReporting
	s.timing.hasLast = false
}

func (s *Slot) canPersistTimingLocked() bool {
	return !s.failed && s.pair != (record{}) && !s.legacy() && s.timing.store != nil
}

// A slow filesystem must not hold up the ARI event reader, the Pixel's
// authenticated poll or a handset. Coalesce queued saves. Pairing removals
// still wait for the purge. Stop only after the listener has stopped.
func (s *Slot) startTimingWriter() func() {
	wake := make(chan struct{}, 1)
	stop := make(chan struct{})
	done := make(chan struct{})
	s.timing.wake = wake
	go func() {
		defer close(done)
		for {
			select {
			case <-wake:
				s.flushStores()
			case <-stop:
				s.flushTiming()
				s.saveRadioOnStop()
				return
			}
		}
	}()
	return func() { close(stop); <-done }
}

// stageTimingSaveLocked snapshots s.timing under s.mu without doing disk I/O.
// Callers must call s.flushTiming after releasing s.mu when it returns true.
func (s *Slot) stageTimingSaveLocked() bool {
	if !s.canPersistTimingLocked() {
		return false
	}
	data, err := s.pair.encodeTimingSnapshot(s.timing.entries, s.timing.pixelReporting)
	if err != nil {
		s.timing.logPersistErrorLocked(false)
		return false
	}
	s.timing.gen++
	s.timing.pending = &timingWrite{gen: s.timing.gen, data: data}
	if s.timing.wake != nil {
		select {
		case s.timing.wake <- struct{}{}:
		default:
		}
		return false
	}
	return true
}

func (l *timingLog) logPersistErrorLocked(purge bool) {
	kind := persistErrSave
	msg := "gateway timing history could not be saved"
	if purge {
		kind = persistErrPurge
		msg = "gateway timing history could not be removed"
	}
	if l.lastPersistErrKind == kind {
		return
	}
	l.lastPersistErrKind = kind
	l.logger().Warn(msg)
}

// flushTiming drains the newest pending timing save or purge outside s.mu.
// Disk I/O is serialized by timing.ioMu so call-path locks (Slot.mu) never wait
// on disk, and monotonic generations prevent an older save from overwriting a
// newer save or resurrecting a purged file.
func (s *Slot) flushTiming() {
	s.timing.ioMu.Lock()
	defer s.timing.ioMu.Unlock()

	for {
		s.mu.Lock()
		job := s.timing.pending
		if job == nil || job.gen <= s.timing.writtenGen {
			s.timing.pending = nil
			s.mu.Unlock()
			return
		}
		s.timing.pending = nil
		st := s.timing.store
		s.mu.Unlock()

		if st == nil {
			s.mu.Lock()
			if job.gen > s.timing.writtenGen {
				s.timing.writtenGen = job.gen
			}
			s.mu.Unlock()
			return
		}

		var err error
		if job.purge {
			err = st.purge()
		} else {
			err = st.save(job.data)
		}

		s.mu.Lock()
		if err != nil {
			s.timing.logPersistErrorLocked(job.purge)
			if s.timing.pending == nil {
				s.mu.Unlock()
				return
			}
			s.mu.Unlock()
			continue
		}
		s.timing.lastPersistErrKind = persistErrNone
		if job.gen > s.timing.writtenGen {
			s.timing.writtenGen = job.gen
		}
		s.mu.Unlock()
	}
}
