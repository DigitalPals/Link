package gateway

import (
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"os"
	"path/filepath"
	"syscall"

	client "github.com/DigitalPals/link/server/callsvc/contract"
	c "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
)

const (
	managementFileName      = "management.json"
	managementTempPattern   = ".management-*"
	managementSchemaVersion = 1
	maxManagementFileBytes  = 4096
)

var (
	errManagementDirNotPrivate = errors.New("gateway management directory is not private")
	errManagementFileInvalid   = errors.New("gateway management file is invalid")
	errManagementFileTooLarge  = errors.New("gateway management file exceeds size limit")
	errManagementUnavailable   = errors.New("gateway management store unavailable")
)

type managementPrefs = c.Management

type persistedManagementFile struct {
	Version int `json:"version"`
	managementPrefs
}

// managementEnvelope binds the persisted choices to the current pairing's
// credential and binding digests, like timing.json. A failed purge or partial
// backup restore can never carry an old pairing's choices to a new Pixel, and
// pairing.json stays unchanged for older binaries on rollback.
type managementEnvelope struct {
	Snapshot json.RawMessage `json:"snapshot"`
	Tag      string          `json:"tag"`
}

type managementStore struct {
	dirPath  string
	path     string
	saveFn   func([]byte) error // test seam; nil uses atomic file save
	removeFn func() error       // test seam; nil uses file remove + dir sync
}

type managementState struct {
	prefs managementPrefs
	store *managementStore
	log   *slog.Logger
}

func (m *managementState) logger() *slog.Logger {
	if m.log != nil {
		return m.log
	}
	return slog.Default()
}

func newManagementStore(dirPath string) *managementStore {
	return &managementStore{
		dirPath: dirPath,
		path:    filepath.Join(dirPath, managementFileName),
	}
}

func (st *managementStore) save(data []byte) error {
	if st.saveFn != nil {
		return st.saveFn(data)
	}
	if checkPrivate(st.dirPath, true) != "" {
		return errManagementDirNotPrivate
	}
	return persistPrivateBytes(st.dirPath, st.path, managementTempPattern, data)
}

func (st *managementStore) purge() error {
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

// defaultManagementRevision derives a deterministic, non-secret 16-char
// lowercase hex revision scoped to this pairing before any management patch.
// Existing pairings without management.json get a stable initial revision across
// restarts without modifying pairing.json, while every new pairing gets its own
// distinct revision from its fresh random credential and binding.
func defaultManagementRevision(pair record) string {
	h := sha256.New()
	h.Write([]byte("Link Gateway management v1\n"))
	h.Write(pair.Credential[:])
	h.Write(pair.Binding[:])
	sum := h.Sum(nil)
	return hex.EncodeToString(sum[:8])
}

func newManagementRevision(previous string) string {
	for {
		var b [8]byte
		_, _ = rand.Read(b[:])
		if rev := hex.EncodeToString(b[:]); rev != previous {
			return rev
		}
	}
}

func (r record) managementTag(snapshot []byte) string {
	h := hmac.New(sha256.New, r.Credential[:])
	h.Write([]byte("link-gateway-management-v1"))
	h.Write(r.Binding[:])
	h.Write(snapshot)
	return hex.EncodeToString(h.Sum(nil))
}

func (r record) encodeManagementSnapshot(p managementPrefs) ([]byte, error) {
	if !client.GatewayManagementRevision(p.Revision) {
		return nil, errManagementFileInvalid
	}
	snapshot, err := json.Marshal(persistedManagementFile{Version: managementSchemaVersion, managementPrefs: p})
	if err != nil {
		return nil, err
	}
	data, err := json.Marshal(managementEnvelope{
		Snapshot: snapshot,
		Tag:      r.managementTag(snapshot),
	})
	if err != nil {
		return nil, err
	}
	if len(data) > maxManagementFileBytes {
		return nil, errManagementFileTooLarge
	}
	return data, nil
}

func (r record) readManagement(raw []byte) (managementPrefs, error) {
	var envelope managementEnvelope
	if json.Unmarshal(raw, &envelope) != nil || !hmac.Equal([]byte(envelope.Tag), []byte(r.managementTag(envelope.Snapshot))) {
		return managementPrefs{}, errManagementFileInvalid
	}
	var file persistedManagementFile
	if json.Unmarshal(envelope.Snapshot, &file) != nil {
		return managementPrefs{}, errManagementFileInvalid
	}
	if file.Version != managementSchemaVersion || !client.GatewayManagementRevision(file.Revision) {
		return managementPrefs{}, errManagementFileInvalid
	}
	return file.managementPrefs, nil
}

func (st *managementStore) load(pair record) (managementPrefs, bool, error) {
	if _, err := os.Lstat(st.path); os.IsNotExist(err) {
		return managementPrefs{}, false, nil
	}
	if checkPrivate(st.path, false) != "" {
		return managementPrefs{}, true, errManagementFileInvalid
	}
	f, err := os.OpenFile(st.path, os.O_RDONLY|syscall.O_NOFOLLOW, 0)
	if err != nil {
		if os.IsNotExist(err) {
			return managementPrefs{}, false, nil
		}
		return managementPrefs{}, true, err
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil {
		return managementPrefs{}, true, err
	}
	if !info.Mode().IsRegular() || info.Sys().(*syscall.Stat_t).Uid != uint32(os.Geteuid()) || info.Mode().Perm()&0077 != 0 {
		return managementPrefs{}, true, errManagementFileInvalid
	}
	raw, err := io.ReadAll(io.LimitReader(f, maxManagementFileBytes+1))
	if err != nil {
		return managementPrefs{}, true, err
	}
	if len(raw) > maxManagementFileBytes {
		return managementPrefs{}, true, errManagementFileTooLarge
	}
	prefs, err := pair.readManagement(raw)
	if err != nil {
		return managementPrefs{}, true, err
	}
	return prefs, true, nil
}

// initManagementStore attaches pairing-scoped management persistence at
// startup. Missing or legacy/unpaired files default off without blocking
// startup or affecting call/SMS routes.
func (s *Slot) initManagementStore(dirPath string) {
	st := newManagementStore(dirPath)
	s.management.store = st
	if s.pair == (record{}) || s.pair.Supervised {
		s.management.prefs = managementPrefs{}
		if err := st.purge(); err != nil {
			s.management.logger().Warn("gateway management settings could not be removed")
		}
		return
	}
	prefs, exists, err := st.load(s.pair)
	if err != nil {
		s.management.logger().Warn("gateway management settings invalid; defaulting off")
		s.management.prefs = managementPrefs{Revision: defaultManagementRevision(s.pair)}
		return
	}
	if !exists {
		s.management.prefs = managementPrefs{Revision: defaultManagementRevision(s.pair)}
		return
	}
	s.management.prefs = prefs
}

func (s *Slot) managementStoreLocked() *managementStore {
	if s.management.store == nil && s.smsDir != nil {
		s.management.store = newManagementStore(s.smsDir.Name())
	}
	return s.management.store
}

func (s *Slot) managementPrefsLocked() managementPrefs {
	if s.management.prefs.Revision == "" && s.usable() {
		s.management.prefs = managementPrefs{Revision: defaultManagementRevision(s.pair)}
	}
	return s.management.prefs
}

func (s *Slot) managementViewLocked(fresh bool) *client.GatewayManagement {
	prefs := s.managementPrefsLocked()
	out := &client.GatewayManagement{
		Revision: prefs.Revision,
		Silent:   prefs.Silent,
		Screen:   prefs.Screen,
		Media:    prefs.Media,
	}
	if fresh && s.live.report != nil && s.live.report.Management != nil {
		out.Report = s.live.report.Management.Client()
	}
	return out
}

func (s *Slot) challengeManagementLocked(reads map[string]bool) {
	if s.legacy() || !reads[c.ReadsManagement] {
		return
	}
	prefs := s.managementPrefsLocked()
	s.pending.challenge.Management = &prefs
}

func (s *Slot) saveManagementLocked(next managementPrefs) error {
	st := s.managementStoreLocked()
	if st == nil {
		return errManagementUnavailable
	}
	data, err := s.pair.encodeManagementSnapshot(next)
	if err != nil {
		return err
	}
	return st.save(data)
}

func (s *Slot) purgeManagementLocked() {
	s.management.prefs = managementPrefs{}
	if st := s.managementStoreLocked(); st != nil {
		if err := st.purge(); err != nil {
			s.management.logger().Warn("gateway management settings could not be removed")
		}
	}
}

// setManagementLocked applies a validated management patch for the current
// pairing. It persists atomically before updating memory, without clearing
// call/SMS readiness, reloading Asterisk, touching routes or failing the slot
// on write error.
func (s *Slot) setManagementLocked(patch *client.GatewayManagementPatch) (client.GatewayStatus, client.ErrorCode) {
	cur := s.managementPrefsLocked()
	if patch.Revision != cur.Revision {
		return s.status(), client.ErrSettingsChanged
	}
	next := cur
	if patch.Silent != nil {
		next.Silent = *patch.Silent
	}
	if patch.Screen != nil {
		next.Screen = *patch.Screen
	}
	if patch.Media != nil {
		next.Media = *patch.Media
	}
	reapply := patch.Reapply != nil && *patch.Reapply
	if next == cur && !reapply {
		return s.status(), ""
	}
	next.Reapply = reapply
	next.Revision = newManagementRevision(cur.Revision)
	if err := s.saveManagementLocked(next); err != nil {
		return s.status(), client.ErrGatewayUnavailable
	}
	s.management.prefs = next
	return s.status(), ""
}
