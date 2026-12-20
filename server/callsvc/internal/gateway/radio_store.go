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
	"syscall"

	client "github.com/DigitalPals/link/server/callsvc/contract"
)

// The 24-hour reception history survives a restart in private radio.json,
// so a deploy no longer empties the Status screen's strip. It holds only
// 5-minute buckets: UTC start, fewest and most bars, network kind and
// whether service dropped. Never the latest sample, which is aged by the
// boot clock. Bound to the pairing like timing.json, so a new or ended
// pairing never shows another Pixel's history.

const (
	radioFileName      = "radio.json"
	radioTempPattern   = ".radio-*"
	radioSchemaVersion = 1
	// maxRadioBuckets is one more than a day of buckets: the window can
	// touch 289 bucket starts.
	maxRadioBuckets = int(client.GatewayRadioHistory/client.GatewayRadioBucketDuration) + 1
	// maxRadioFileBytes bounds the file on read and write; a full day is
	// about 25 KB.
	maxRadioFileBytes = 64 * 1024
)

var (
	errRadioDirNotPrivate = errors.New("gateway radio directory is not private")
	errRadioFileInvalid   = errors.New("gateway radio file is invalid")
	errRadioFileTooLarge  = errors.New("gateway radio file exceeds size limit")
)

type persistedRadioFile struct {
	Version int                         `json:"version"`
	Buckets []client.GatewayRadioBucket `json:"buckets"`
}

type radioEnvelope struct {
	Snapshot json.RawMessage `json:"snapshot"`
	Tag      string          `json:"tag"`
}

type radioStore struct {
	dirPath string
	path    string
}

func newRadioStore(dirPath string) *radioStore {
	return &radioStore{dirPath: dirPath, path: filepath.Join(dirPath, radioFileName)}
}

func (st *radioStore) save(data []byte) error {
	if checkPrivate(st.dirPath, true) != "" {
		return errRadioDirNotPrivate
	}
	return persistPrivateBytes(st.dirPath, st.path, radioTempPattern, data)
}

func (st *radioStore) purge() error {
	err := os.Remove(st.path)
	if os.IsNotExist(err) {
		return nil
	}
	if err != nil {
		return err
	}
	return syncDir(st.dirPath)
}

func (r record) radioTag(snapshot []byte) string {
	h := hmac.New(sha256.New, r.Credential[:])
	h.Write([]byte("link-gateway-radio-v1"))
	h.Write(r.Binding[:])
	h.Write(snapshot)
	return hex.EncodeToString(h.Sum(nil))
}

func (r record) encodeRadio(buckets []radioBucket) ([]byte, error) {
	file := persistedRadioFile{Version: radioSchemaVersion, Buckets: make([]client.GatewayRadioBucket, 0, len(buckets))}
	for _, b := range buckets {
		file.Buckets = append(file.Buckets, b.view())
	}
	if !validRadioBuckets(file.Buckets) {
		return nil, errRadioFileInvalid
	}
	snapshot, err := json.Marshal(file)
	if err != nil {
		return nil, err
	}
	data, err := json.Marshal(radioEnvelope{Snapshot: snapshot, Tag: r.radioTag(snapshot)})
	if err != nil {
		return nil, err
	}
	if len(data) > maxRadioFileBytes {
		return nil, errRadioFileTooLarge
	}
	return data, nil
}

func (r record) decodeRadio(raw []byte) ([]radioBucket, error) {
	var envelope radioEnvelope
	if json.Unmarshal(raw, &envelope) != nil || !hmac.Equal([]byte(envelope.Tag), []byte(r.radioTag(envelope.Snapshot))) {
		return nil, errRadioFileInvalid
	}
	var file persistedRadioFile
	if json.Unmarshal(envelope.Snapshot, &file) != nil || file.Version != radioSchemaVersion {
		return nil, errRadioFileInvalid
	}
	for i := range file.Buckets {
		file.Buckets[i].At = file.Buckets[i].At.UTC()
	}
	if !validRadioBuckets(file.Buckets) {
		return nil, errRadioFileInvalid
	}
	out := make([]radioBucket, 0, len(file.Buckets))
	for _, b := range file.Buckets {
		out = append(out, radioBucket{start: b.At, low: b.Low, high: b.High,
			rats: map[client.GatewayRAT]int{b.RAT: 1}, noService: b.NoService})
	}
	return out, nil
}

// validRadioBuckets applies GET /v1/status's rules for radio_history.
func validRadioBuckets(buckets []client.GatewayRadioBucket) bool {
	if len(buckets) > maxRadioBuckets {
		return false
	}
	h := client.GatewayHealth{State: client.GatewayPaired, Calls: client.GatewayRouteOff, SMS: client.GatewayRouteOff,
		RadioHistory: buckets}
	return h.Validate() == nil
}

func (st *radioStore) load(pair record) ([]radioBucket, error) {
	if _, err := os.Lstat(st.path); os.IsNotExist(err) {
		return nil, nil
	}
	if checkPrivate(st.path, false) != "" {
		return nil, errRadioFileInvalid
	}
	f, err := os.OpenFile(st.path, os.O_RDONLY|syscall.O_NOFOLLOW, 0)
	if err != nil {
		if os.IsNotExist(err) {
			return nil, nil
		}
		return nil, err
	}
	defer f.Close()
	raw, err := io.ReadAll(io.LimitReader(f, maxRadioFileBytes+1))
	if err != nil {
		return nil, err
	}
	if len(raw) > maxRadioFileBytes {
		return nil, errRadioFileTooLarge
	}
	return pair.decodeRadio(raw)
}

// initRadioStore attaches the history file at startup: a paired Gateway gets
// its saved history back; without one, any leftover file goes. A bad file
// never fails startup: the history starts empty.
func (s *Slot) initRadioStore(dirPath string) {
	st := newRadioStore(dirPath)
	s.radio.store = st
	if s.pair == (record{}) || s.pair.Supervised {
		if st.purge() != nil {
			s.timing.logger().Warn("gateway radio history could not be removed")
		}
		return
	}
	buckets, err := st.load(s.pair)
	if err != nil {
		s.timing.logger().Warn("gateway radio history invalid; starting empty")
		return
	}
	s.radio.buckets = buckets
}

// stageRadioSaveLocked snapshots the history under s.mu without disk I/O
// and wakes the writer. It returns true when there is no writer, so the
// caller must call s.flushRadio after releasing s.mu.
func (s *Slot) stageRadioSaveLocked() bool {
	r := &s.radio
	if r.store == nil || s.pair == (record{}) || s.legacy() {
		return false
	}
	data, err := s.pair.encodeRadio(r.buckets)
	if err != nil {
		r.logPersistErrorLocked(s, false)
		return false
	}
	r.gen++
	r.pending = &timingWrite{gen: r.gen, data: data}
	return s.wakeWriterLocked()
}

// stagePurgeLocked queues the file's removal after a new or ended pairing.
func (r *radioState) stagePurgeLocked() {
	if r.store != nil {
		r.gen++
		r.pending = &timingWrite{gen: r.gen, purge: true}
	}
}

// wakeWriterLocked nudges the writer; false when it runs, true when there
// is none and the caller flushes.
func (s *Slot) wakeWriterLocked() bool {
	if s.timing.wake == nil {
		return true
	}
	select {
	case s.timing.wake <- struct{}{}:
	default:
	}
	return false
}

func (r *radioState) logPersistErrorLocked(s *Slot, purge bool) {
	kind, msg := persistErrSave, "gateway radio history could not be saved"
	if purge {
		kind, msg = persistErrPurge, "gateway radio history could not be removed"
	}
	if r.lastPersistErrKind == kind {
		return
	}
	r.lastPersistErrKind = kind
	s.timing.logger().Warn(msg)
}

// flushRadio writes the newest pending save or purge outside s.mu, as
// flushTiming does: an older save never overwrites a newer one or brings
// back a purged file.
func (s *Slot) flushRadio() {
	r := &s.radio
	r.ioMu.Lock()
	defer r.ioMu.Unlock()
	for {
		s.mu.Lock()
		job := r.pending
		r.pending = nil
		if job == nil || job.gen <= r.writtenGen || r.store == nil {
			s.mu.Unlock()
			return
		}
		st := r.store
		s.mu.Unlock()

		var err error
		if job.purge {
			err = st.purge()
		} else {
			err = st.save(job.data)
		}

		s.mu.Lock()
		if err != nil {
			r.logPersistErrorLocked(s, job.purge)
			if r.pending == nil {
				s.mu.Unlock()
				return
			}
			s.mu.Unlock()
			continue
		}
		r.lastPersistErrKind = persistErrNone
		r.writtenGen = max(r.writtenGen, job.gen)
		s.mu.Unlock()
	}
}

// saveRadioOnStop keeps the newest bucket's last samples when Link stops.
func (s *Slot) saveRadioOnStop() {
	s.mu.Lock()
	s.stageRadioSaveLocked()
	s.mu.Unlock()
	s.flushRadio()
}

// flushStores writes both private diagnostic files.
func (s *Slot) flushStores() {
	s.flushTiming()
	s.flushRadio()
}

// storeGens are the timing and radio save generations, to tell whether a
// locked step staged a write.
func (s *Slot) storeGens() [2]uint64 { return [2]uint64{s.timing.gen, s.radio.gen} }

// The radio bucket as the apps and the file see it.
func (b radioBucket) view() client.GatewayRadioBucket {
	return client.GatewayRadioBucket{At: b.start.UTC(), Low: b.low, High: b.high, RAT: b.rat(), NoService: b.noService}
}
