package main

import (
	"context"
	"database/sql"
	"encoding/hex"
	"errors"
	"net/url"
	"os"
	"path/filepath"
	"syscall"
	"time"

	"github.com/ncruces/go-sqlite3"
	"github.com/ncruces/go-sqlite3/driver"
	_ "github.com/ncruces/go-sqlite3/vfs/xts"
	"go.mau.fi/whatsmeow/store"
	"go.mau.fi/whatsmeow/store/sqlstore"
	waLog "go.mau.fi/whatsmeow/util/log"
)

const testSendSchemaSQL = `
CREATE TABLE IF NOT EXISTS link_whatsapp_test_send (
	recipient_mac BLOB PRIMARY KEY,
	state TEXT NOT NULL,
	updated_at INTEGER NOT NULL
);
`

type sessionStore struct {
	path      string
	lease     *os.File
	db        *sql.DB
	container *sqlstore.Container
}

func openSessionStore(ctx context.Context, dbPath, dbKeyHex string) (*sessionStore, error) {
	if dbPath == "" {
		return nil, newAPIError(500, ErrCodeInvalidConfig)
	}
	rawKey, err := decodeHex32NonZero(dbKeyHex)
	if err != nil {
		return nil, newAPIError(500, ErrCodeInvalidConfig)
	}
	normKeyHex := hex.EncodeToString(rawKey)

	absPath, err := filepath.Abs(dbPath)
	if err != nil {
		return nil, newAPIError(500, ErrCodeInvalidPermissions)
	}
	if err := ensurePrivateDBFiles(absPath); err != nil {
		return nil, err
	}

	// Only one server may recover in-flight sends or connect this session.
	// Lock its private directory so closing SQLite's own descriptors cannot
	// release the lock. A process exit releases it without a stale lockfile.
	lease, err := os.Open(filepath.Dir(absPath))
	if err != nil {
		return nil, newAPIError(500, ErrCodeInvalidPermissions)
	}
	owned := false
	defer func() {
		if !owned {
			_ = lease.Close()
		}
	}()
	if syscall.Flock(int(lease.Fd()), syscall.LOCK_EX|syscall.LOCK_NB) != nil {
		return nil, newAPIError(500, ErrCodeDatabase)
	}

	dsn := (&url.URL{
		Scheme:   "file",
		Path:     filepath.ToSlash(absPath),
		RawQuery: "vfs=xts&_txlock=immediate",
	}).String()

	db, err := driver.Open(dsn, func(conn *sqlite3.Conn) error {
		// Key MUST be the very first PRAGMA executed on each connection.
		if err := conn.Exec("PRAGMA hexkey='" + normKeyHex + "'"); err != nil {
			return err
		}
		if err := conn.Exec("PRAGMA busy_timeout = 10000"); err != nil {
			return err
		}
		if err := conn.Exec("PRAGMA foreign_keys = ON"); err != nil {
			return err
		}
		if err := conn.Exec("PRAGMA temp_store = memory"); err != nil {
			return err
		}
		if err := conn.Exec("PRAGMA journal_mode = WAL"); err != nil {
			return err
		}
		if err := conn.Exec("PRAGMA synchronous = FULL"); err != nil {
			return err
		}
		return nil
	})
	if err != nil {
		return nil, newAPIError(500, ErrCodeDatabase)
	}
	db.SetMaxOpenConns(1)

	cleanup := true
	defer func() {
		if cleanup {
			_ = db.Close()
		}
	}()

	var fkEnabled bool
	if err := db.QueryRowContext(ctx, "PRAGMA foreign_keys").Scan(&fkEnabled); err != nil || !fkEnabled {
		return nil, newAPIError(500, ErrCodeDatabase)
	}
	var tableCount int
	if err := db.QueryRowContext(ctx, "SELECT count(*) FROM sqlite_master").Scan(&tableCount); err != nil {
		return nil, newAPIError(500, ErrCodeDatabase)
	}

	container := sqlstore.NewWithDB(db, "sqlite3", waLog.Noop)
	if err := container.Upgrade(ctx); err != nil {
		return nil, newAPIError(500, ErrCodeDatabase)
	}
	if _, err := db.ExecContext(ctx, testSendSchemaSQL); err != nil {
		return nil, newAPIError(500, ErrCodeDatabase)
	}
	// Any test send left in_flight across a crash/restart has an uncertain outcome.
	if _, err := db.ExecContext(ctx,
		"UPDATE link_whatsapp_test_send SET state = ?, updated_at = ? WHERE state = ?",
		string(TestSendUncertain), time.Now().Unix(), string(TestSendInFlight),
	); err != nil {
		return nil, newAPIError(500, ErrCodeDatabase)
	}

	tightenDBSidecarPerms(absPath)

	cleanup = false
	owned = true
	return &sessionStore{
		lease:     lease,
		path:      absPath,
		db:        db,
		container: container,
	}, nil
}

func (s *sessionStore) Close() error {
	if s == nil {
		return nil
	}
	if s.lease != nil {
		defer s.lease.Close()
	}
	if s.db != nil {
		_, _ = s.db.Exec("PRAGMA wal_checkpoint(TRUNCATE)")
	}
	if s.container != nil {
		return s.container.Close()
	}
	if s.db != nil {
		return s.db.Close()
	}
	return nil
}

func (s *sessionStore) GetAllDevices(ctx context.Context) ([]*store.Device, error) {
	devices, err := s.container.GetAllDevices(ctx)
	if err != nil {
		return nil, newAPIError(500, ErrCodeDatabase)
	}
	return devices, nil
}

func (s *sessionStore) NewDevice() *store.Device {
	return s.container.NewDevice()
}

func (s *sessionStore) GetTestSend(ctx context.Context, recipientMAC []byte) (TestSendState, bool, error) {
	var raw string
	err := s.db.QueryRowContext(ctx,
		"SELECT state FROM link_whatsapp_test_send WHERE recipient_mac = ?",
		recipientMAC,
	).Scan(&raw)
	if errors.Is(err, sql.ErrNoRows) {
		return TestSendNone, false, nil
	}
	if err != nil {
		return TestSendNone, false, newAPIError(500, ErrCodeDatabase)
	}
	return parseTestSendState(raw), true, nil
}

func (s *sessionStore) LastTestSend(ctx context.Context) (TestSendState, error) {
	var raw string
	err := s.db.QueryRowContext(ctx,
		"SELECT state FROM link_whatsapp_test_send ORDER BY rowid DESC LIMIT 1",
	).Scan(&raw)
	if errors.Is(err, sql.ErrNoRows) {
		return TestSendNone, nil
	}
	if err != nil {
		return TestSendNone, newAPIError(500, ErrCodeDatabase)
	}
	return parseTestSendState(raw), nil
}

func (s *sessionStore) SetTestSend(ctx context.Context, recipientMAC []byte, state TestSendState) error {
	_, err := s.db.ExecContext(ctx,
		`INSERT INTO link_whatsapp_test_send (recipient_mac, state, updated_at)
		 VALUES (?, ?, ?)
		 ON CONFLICT(recipient_mac) DO UPDATE SET state = excluded.state, updated_at = excluded.updated_at`,
		recipientMAC, string(state), time.Now().Unix(),
	)
	if err != nil {
		return newAPIError(500, ErrCodeDatabase)
	}
	return nil
}

func (s *sessionStore) DeleteTestSend(ctx context.Context, recipientMAC []byte) error {
	_, err := s.db.ExecContext(ctx,
		"DELETE FROM link_whatsapp_test_send WHERE recipient_mac = ?",
		recipientMAC,
	)
	if err != nil {
		return newAPIError(500, ErrCodeDatabase)
	}
	return nil
}

func (s *sessionStore) UpgradeTestSendReceipt(ctx context.Context, recipientMAC []byte, receiptState TestSendState) error {
	if receiptState != TestSendDelivered && receiptState != TestSendRead {
		return nil
	}
	cur, ok, err := s.GetTestSend(ctx, recipientMAC)
	if err != nil || !ok {
		return err
	}
	if cur == TestSendRead {
		return nil
	}
	if cur == TestSendDelivered && receiptState == TestSendDelivered {
		return nil
	}
	return s.SetTestSend(ctx, recipientMAC, receiptState)
}

func parseTestSendState(s string) TestSendState {
	switch TestSendState(s) {
	case TestSendInFlight, TestSendSent, TestSendDelivered, TestSendRead, TestSendUncertain:
		return TestSendState(s)
	default:
		return TestSendUncertain
	}
}

func ensurePrivateDir(dir string) error {
	if dir == "" {
		return newAPIError(500, ErrCodeInvalidPermissions)
	}
	clean := filepath.Clean(dir)
	info, err := os.Lstat(clean)
	if errors.Is(err, os.ErrNotExist) {
		if err := os.MkdirAll(clean, 0o700); err != nil {
			return newAPIError(500, ErrCodeInvalidPermissions)
		}
		if err := os.Chmod(clean, 0o700); err != nil {
			return newAPIError(500, ErrCodeInvalidPermissions)
		}
		info, err = os.Lstat(clean)
		if err != nil {
			return newAPIError(500, ErrCodeInvalidPermissions)
		}
	} else if err != nil {
		return newAPIError(500, ErrCodeInvalidPermissions)
	}
	if info.Mode()&os.ModeSymlink != 0 || !info.IsDir() {
		return newAPIError(500, ErrCodeInvalidPermissions)
	}
	if info.Mode().Perm()&0o077 != 0 {
		return newAPIError(500, ErrCodeInvalidPermissions)
	}
	st, ok := info.Sys().(*syscall.Stat_t)
	if !ok || st.Uid != uint32(os.Geteuid()) {
		return newAPIError(500, ErrCodeInvalidPermissions)
	}
	return nil
}

func ensurePrivateDBFiles(dbPath string) error {
	if err := ensurePrivateDir(filepath.Dir(dbPath)); err != nil {
		return err
	}
	info, err := os.Lstat(dbPath)
	if errors.Is(err, os.ErrNotExist) {
		f, openErr := os.OpenFile(dbPath, os.O_RDWR|os.O_CREATE|os.O_EXCL|syscall.O_NOFOLLOW, 0o600)
		if openErr != nil {
			return newAPIError(500, ErrCodeInvalidPermissions)
		}
		_ = f.Close()
		info, err = os.Lstat(dbPath)
		if err != nil {
			return newAPIError(500, ErrCodeInvalidPermissions)
		}
	} else if err != nil {
		return newAPIError(500, ErrCodeInvalidPermissions)
	}
	if err := verifyPrivateRegularFile(info); err != nil {
		return err
	}
	for _, suffix := range []string{"-wal", "-shm", "-journal"} {
		sideInfo, sideErr := os.Lstat(dbPath + suffix)
		if errors.Is(sideErr, os.ErrNotExist) {
			continue
		}
		if sideErr != nil {
			return newAPIError(500, ErrCodeInvalidPermissions)
		}
		if err := verifyPrivateRegularFile(sideInfo); err != nil {
			return err
		}
	}
	return nil
}

func verifyPrivateRegularFile(info os.FileInfo) error {
	if info.Mode()&os.ModeSymlink != 0 || !info.Mode().IsRegular() {
		return newAPIError(500, ErrCodeInvalidPermissions)
	}
	if info.Mode().Perm()&0o077 != 0 {
		return newAPIError(500, ErrCodeInvalidPermissions)
	}
	st, ok := info.Sys().(*syscall.Stat_t)
	if !ok || st.Uid != uint32(os.Geteuid()) {
		return newAPIError(500, ErrCodeInvalidPermissions)
	}
	return nil
}

func tightenDBSidecarPerms(dbPath string) {
	for _, path := range []string{dbPath, dbPath + "-wal", dbPath + "-shm", dbPath + "-journal"} {
		info, err := os.Lstat(path)
		if err == nil && info.Mode().IsRegular() && info.Mode().Perm()&0o077 != 0 {
			_ = os.Chmod(path, 0o600)
		}
	}
}

func prepareSocketPath(socketPath string) error {
	if socketPath == "" {
		return newAPIError(500, ErrCodeInvalidPermissions)
	}
	absSock, err := filepath.Abs(socketPath)
	if err != nil {
		return newAPIError(500, ErrCodeInvalidPermissions)
	}
	if err := ensurePrivateDir(filepath.Dir(absSock)); err != nil {
		return err
	}
	info, err := os.Lstat(absSock)
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	if err != nil {
		return newAPIError(500, ErrCodeInvalidPermissions)
	}
	// Never unlink symlinks, regular files, or directories at the socket path.
	if info.Mode()&os.ModeSymlink != 0 || info.Mode()&os.ModeSocket == 0 {
		return newAPIError(500, ErrCodeInvalidPermissions)
	}
	st, ok := info.Sys().(*syscall.Stat_t)
	if !ok || st.Uid != uint32(os.Geteuid()) {
		return newAPIError(500, ErrCodeInvalidPermissions)
	}
	if err := os.Remove(absSock); err != nil {
		return newAPIError(500, ErrCodeSocket)
	}
	return nil
}
