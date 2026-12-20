// Package apprelease keeps the published Android APKs that update
// themselves through Link: the Link app's (GET /v1/app/android and GET
// /v1/app/android/apk) and, apart from it, Link Gateway's (the Gateway
// listener's /gateway/v1/release and /gateway/v1/release/apk, only for the
// paired Pixel).
//
// Layout under the service's state directory (0700 directories, 0600 files):
//
//	app/android/manifest.json          the Link app's release (contract.AndroidAppRelease)
//	app/android/link-<sha256>.apk      the APK it describes
//	app/gateway/manifest.json          Link Gateway's release (the same fields)
//	app/gateway/gateway-<sha256>.apk   the APK it describes
//
// A publish writes the APK under its content-addressed name and fsyncs it,
// then replaces the manifest atomically (temp file, fsync, rename, directory
// fsync) and only then removes older APKs. A reader that opened an APK keeps
// reading that file even when a publish removes its name, so a download never
// mixes two releases. The service reads the manifest on every request: a
// publish needs no restart.
package apprelease

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
	"syscall"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	gw "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
)

const (
	manifestName = "manifest.json"
	lockName     = ".publish.lock"
	apkSuffix    = ".apk"
)

// ErrNotPublished means no release has been published.
var ErrNotPublished = errors.New("no release published")

// ErrNotNewer refuses a publish whose version code is not above the published one.
var ErrNotNewer = errors.New("version code is not higher than the published one")

// Store is one app's release directory under a state directory.
type Store struct {
	dir          string
	prefix       string // Of each APK's file name.
	downloadPath string // Where the release is served.
	gateway      bool   // Link Gateway's: the Gateway's version and size rules.
}

// New returns the Link app's store under stateDir (<stateDir>/app/android).
// Nothing is created until the first publish.
func New(stateDir string) *Store {
	return &Store{dir: filepath.Join(stateDir, "app", "android"), prefix: "link-", downloadPath: contract.PathAppAndroidAPK}
}

// NewGateway returns Link Gateway's store under stateDir
// (<stateDir>/app/gateway), apart from the Link app's: a Gateway release is
// never served to the Link app, nor the Link app's to the Gateway. Nothing
// is created until the first publish.
func NewGateway(stateDir string) *Store {
	return &Store{dir: filepath.Join(stateDir, "app", "gateway"), prefix: "gateway-", downloadPath: gw.ReleaseAPKPath, gateway: true}
}

// Gateway reports whether this is Link Gateway's store.
func (s *Store) Gateway() bool { return s.gateway }

// Wire is a Gateway release as the paired Pixel receives it.
func Wire(rel contract.AndroidAppRelease) gw.Release {
	return gw.Release{VersionCode: int64(rel.VersionCode), VersionName: rel.VersionName, SizeBytes: rel.SizeBytes, SHA256: rel.SHA256}
}

// validate checks a release as this store keeps and serves it.
func (s *Store) validate(rel contract.AndroidAppRelease) error {
	if !s.gateway {
		return rel.Validate()
	}
	switch {
	case rel.VersionCode < 1 || rel.VersionCode > gw.MaxVersionCode:
		return fmt.Errorf("version_code must be 1 to %d", gw.MaxVersionCode)
	case !contract.GatewayAppVersion(rel.VersionName):
		return errors.New("version_name must be a Gateway version such as 0.12.0")
	case rel.SizeBytes < 1 || rel.SizeBytes > gw.MaxAPKBytes:
		return errors.New("size_bytes out of range")
	case !contract.ValidSHA256Hex(rel.SHA256):
		return errors.New("sha256 must be 64 lowercase hex digits")
	case !contract.ValidReleaseNotes(rel.ReleaseNotes):
		return errors.New("release_notes must be at most 4000 characters of text")
	case rel.PublishedAt.IsZero():
		return errors.New("published_at missing")
	case rel.DownloadPath != s.downloadPath:
		return errors.New("download_path must be " + s.downloadPath)
	case !Wire(rel).Valid():
		return errors.New("not a valid Gateway release")
	}
	return nil
}

// Dir is the release directory.
func (s *Store) Dir() string { return s.dir }

// Current returns the published release, or ErrNotPublished.
func (s *Store) Current() (contract.AndroidAppRelease, error) {
	var rel contract.AndroidAppRelease
	b, err := os.ReadFile(filepath.Join(s.dir, manifestName))
	if errors.Is(err, os.ErrNotExist) {
		return rel, ErrNotPublished
	}
	if err != nil {
		return rel, fmt.Errorf("read manifest: %w", err)
	}
	if err := json.Unmarshal(b, &rel); err != nil {
		return rel, fmt.Errorf("decode manifest: %w", err)
	}
	if err := s.validate(rel); err != nil {
		return rel, fmt.Errorf("manifest: %w", err)
	}
	return rel, nil
}

// Open returns the published release and its APK, opened for reading. The
// caller closes the file. The file's size is checked against the manifest.
func (s *Store) Open() (*os.File, contract.AndroidAppRelease, error) {
	// A publish may replace the manifest and remove the old APK between
	// reading the one and opening the other: read the manifest again then.
	for attempt := 0; ; attempt++ {
		rel, err := s.Current()
		if err != nil {
			return nil, rel, err
		}
		f, err := os.Open(s.apkPath(rel.SHA256))
		if errors.Is(err, os.ErrNotExist) && attempt < 2 {
			continue
		}
		if err != nil {
			return nil, rel, fmt.Errorf("open apk: %w", err)
		}
		st, err := f.Stat()
		if err != nil || !st.Mode().IsRegular() || st.Size() != rel.SizeBytes {
			_ = f.Close()
			return nil, rel, errors.New("apk does not match the manifest")
		}
		return f, rel, nil
	}
}

// PublishRequest describes one publish.
type PublishRequest struct {
	APKPath     string
	VersionCode int
	VersionName string
	Notes       string
	// Force allows a version code that is not above the published one (a
	// rollback on the server; Android itself refuses to install a downgrade).
	Force bool
	Now   time.Time
}

// Publish copies the APK into the store, computing its size and SHA-256,
// and makes it the published release.
func (s *Store) Publish(req PublishRequest) (contract.AndroidAppRelease, error) {
	var zero contract.AndroidAppRelease
	notes := strings.TrimSpace(strings.ReplaceAll(req.Notes, "\r\n", "\n"))
	now := req.Now
	if now.IsZero() {
		now = time.Now()
	}
	rel := contract.AndroidAppRelease{
		VersionCode:  req.VersionCode,
		VersionName:  strings.TrimSpace(req.VersionName),
		ReleaseNotes: notes,
		PublishedAt:  now.UTC().Truncate(time.Second),
		DownloadPath: s.downloadPath,
	}
	// Check the fields before touching anything (size and hash come later).
	probe := rel
	probe.SizeBytes, probe.SHA256 = 1, strings.Repeat("0", 64)
	if err := s.validate(probe); err != nil {
		return zero, err
	}

	src, err := os.Open(req.APKPath)
	if err != nil {
		return zero, fmt.Errorf("open apk: %w", err)
	}
	defer src.Close()
	st, err := src.Stat()
	if err != nil {
		return zero, fmt.Errorf("stat apk: %w", err)
	}
	if !st.Mode().IsRegular() {
		return zero, errors.New("apk is not a regular file")
	}
	if st.Size() < 4 || st.Size() > contract.MaxAndroidAPKBytes {
		return zero, fmt.Errorf("apk size %d is outside 4 bytes to %d MB", st.Size(), contract.MaxAndroidAPKBytes>>20)
	}
	magic := make([]byte, 4)
	if _, err := io.ReadFull(src, magic); err != nil || string(magic) != "PK\x03\x04" {
		return zero, errors.New("not an APK (no zip header)")
	}
	if _, err := src.Seek(0, io.SeekStart); err != nil {
		return zero, err
	}

	if err := os.MkdirAll(s.dir, 0o700); err != nil {
		return zero, fmt.Errorf("release dir: %w", err)
	}
	_ = os.Chmod(filepath.Dir(s.dir), 0o700)
	_ = os.Chmod(s.dir, 0o700)

	unlock, err := s.lock()
	if err != nil {
		return zero, err
	}
	defer unlock()

	if cur, err := s.Current(); err == nil {
		if rel.VersionCode <= cur.VersionCode && !req.Force {
			return zero, fmt.Errorf("%w: %d is published, refusing %d (use --force to replace it anyway)", ErrNotNewer, cur.VersionCode, rel.VersionCode)
		}
	} else if !errors.Is(err, ErrNotPublished) && !req.Force {
		return zero, fmt.Errorf("%w (use --force to replace it)", err)
	}

	// The APK: copy while hashing, fsync, then rename to its content name.
	tmp, err := os.CreateTemp(s.dir, ".apk-*.tmp")
	if err != nil {
		return zero, fmt.Errorf("create temp apk: %w", err)
	}
	tmpName := tmp.Name()
	defer func() { _ = os.Remove(tmpName) }()
	if err := tmp.Chmod(0o600); err != nil {
		_ = tmp.Close()
		return zero, err
	}
	h := sha256.New()
	n, err := io.Copy(io.MultiWriter(tmp, h), io.LimitReader(src, contract.MaxAndroidAPKBytes+1))
	if err == nil && (n != st.Size() || n > contract.MaxAndroidAPKBytes) {
		err = errors.New("apk changed while it was copied")
	}
	if err == nil {
		err = tmp.Sync()
	}
	if cerr := tmp.Close(); err == nil {
		err = cerr
	}
	if err != nil {
		return zero, fmt.Errorf("write apk: %w", err)
	}
	rel.SizeBytes = n
	rel.SHA256 = hex.EncodeToString(h.Sum(nil))
	if err := s.validate(rel); err != nil {
		return zero, err
	}
	if err := os.Rename(tmpName, s.apkPath(rel.SHA256)); err != nil {
		return zero, fmt.Errorf("store apk: %w", err)
	}
	syncDir(s.dir)

	// The manifest last: once it is renamed, the new release is published.
	data, err := json.MarshalIndent(rel, "", "  ")
	if err != nil {
		return zero, err
	}
	if err := writeFileAtomic(s.dir, manifestName, append(data, '\n')); err != nil {
		return zero, err
	}

	// Older APKs (and temp files of interrupted publishes) go last.
	s.removeOthers(rel.SHA256)
	return rel, nil
}

func (s *Store) apkPath(sum string) string {
	return filepath.Join(s.dir, s.prefix+sum+apkSuffix)
}

func (s *Store) removeOthers(keep string) {
	entries, err := os.ReadDir(s.dir)
	if err != nil {
		return
	}
	for _, e := range entries {
		name := e.Name()
		stale := strings.HasPrefix(name, s.prefix) && strings.HasSuffix(name, apkSuffix) && name != s.prefix+keep+apkSuffix
		stale = stale || (strings.HasPrefix(name, ".") && strings.HasSuffix(name, ".tmp"))
		if stale {
			_ = os.Remove(filepath.Join(s.dir, name))
		}
	}
	syncDir(s.dir)
}

// lock serializes publishes (flock on a file in the release directory).
func (s *Store) lock() (func(), error) {
	f, err := os.OpenFile(filepath.Join(s.dir, lockName), os.O_CREATE|os.O_RDWR, 0o600)
	if err != nil {
		return nil, fmt.Errorf("lock: %w", err)
	}
	if err := syscall.Flock(int(f.Fd()), syscall.LOCK_EX); err != nil {
		_ = f.Close()
		return nil, fmt.Errorf("lock: %w", err)
	}
	return func() {
		_ = syscall.Flock(int(f.Fd()), syscall.LOCK_UN)
		_ = f.Close()
	}, nil
}

func writeFileAtomic(dir, name string, data []byte) error {
	f, err := os.CreateTemp(dir, "."+name+"-*.tmp")
	if err != nil {
		return fmt.Errorf("create temp %s: %w", name, err)
	}
	tmp := f.Name()
	ok := false
	defer func() {
		if !ok {
			_ = os.Remove(tmp)
		}
	}()
	if err := f.Chmod(0o600); err != nil {
		_ = f.Close()
		return err
	}
	if _, err := f.Write(data); err != nil {
		_ = f.Close()
		return fmt.Errorf("write %s: %w", name, err)
	}
	if err := f.Sync(); err != nil {
		_ = f.Close()
		return fmt.Errorf("sync %s: %w", name, err)
	}
	if err := f.Close(); err != nil {
		return err
	}
	if err := os.Rename(tmp, filepath.Join(dir, name)); err != nil {
		return fmt.Errorf("rename %s: %w", name, err)
	}
	ok = true
	syncDir(dir)
	return nil
}

func syncDir(dir string) {
	if d, err := os.Open(dir); err == nil {
		_ = d.Sync()
		_ = d.Close()
	}
}
