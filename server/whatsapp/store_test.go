package main

import (
	"bytes"
	"context"
	"os"
	"path/filepath"
	"testing"

	"github.com/ncruces/go-sqlite3/driver"
	"go.mau.fi/whatsmeow/proto/waAdv"
	"go.mau.fi/whatsmeow/types"
)

func TestEncryptedStoreCloseReopenAndCiphertextAtRest(t *testing.T) {
	ctx := context.Background()
	dbKeyHex, _, _, cfg := testSecretFixture(t, "31612345678")
	wrongKeyHex := randomHex32(t)

	root := t.TempDir()
	dbDir := filepath.Join(root, "state")
	if err := os.Mkdir(dbDir, 0o700); err != nil {
		t.Fatalf("mkdir: %v", err)
	}
	dbPath := filepath.Join(dbDir, "session.db")

	st, err := openSessionStore(ctx, dbPath, dbKeyHex)
	if err != nil {
		t.Fatalf("openSessionStore: %v", err)
	}

	// Verify file permissions are private (0600) and foreign keys + WAL are enabled.
	info, err := os.Lstat(dbPath)
	if err != nil {
		t.Fatalf("lstat db: %v", err)
	}
	if info.Mode().Perm() != 0o600 {
		t.Fatalf("db mode = %o, want 0600", info.Mode().Perm())
	}
	var fk int
	if err := st.db.QueryRowContext(ctx, "PRAGMA foreign_keys").Scan(&fk); err != nil || fk != 1 {
		t.Fatalf("PRAGMA foreign_keys = %d, err = %v; want 1", fk, err)
	}
	var journalMode string
	if err := st.db.QueryRowContext(ctx, "PRAGMA journal_mode").Scan(&journalMode); err != nil || journalMode != "wal" {
		t.Fatalf("PRAGMA journal_mode = %q, err = %v; want wal", journalMode, err)
	}

	// Save a synthetic whatsmeow device session and a test-send record.
	dev := st.NewDevice()
	jid := types.JID{User: "31612345678", Device: 7, Server: types.DefaultUserServer}
	lid := types.NewJID("98765432101234", types.HiddenUserServer)
	dev.ID = &jid
	dev.LID = lid
	dev.Platform = "android"
	dev.PushName = "CANARY_PUSHNAME_SECRET"
	dev.BusinessName = "CANARY_BIZNAME_SECRET"
	dev.Account = &waAdv.ADVSignedDeviceIdentity{
		Details:             []byte("CANARY_ADV_DETAILS_SECRET"),
		AccountSignatureKey: make([]byte, 32),
		AccountSignature:    make([]byte, 64),
		DeviceSignature:     make([]byte, 64),
	}
	if err := dev.Save(ctx); err != nil {
		t.Fatalf("device.Save: %v", err)
	}

	recMAC := cfg.identity.RecipientMAC("31600000099")
	if err := st.SetTestSend(ctx, recMAC, TestSendInFlight); err != nil {
		t.Fatalf("SetTestSend: %v", err)
	}

	// Verify real whatsmeow client adapter configures no-op logger and no automatic history download.
	realCli := newRealWAClient(dev).(*realWAClient)
	if !realCli.cli.ManualHistorySyncDownload {
		t.Fatal("expected ManualHistorySyncDownload = true")
	}
	if realCli.cli.EnableAutoReconnect || realCli.cli.InitialAutoReconnect {
		t.Fatal("expected whatsmeow internal auto-reconnect disabled")
	}

	// Inspect raw on-disk DB and WAL bytes BEFORE closing to verify encryption at rest.
	canaries := [][]byte{
		[]byte("SQLite format 3"),
		[]byte("31612345678"),
		[]byte("31600000099"),
		[]byte("98765432101234"),
		[]byte("CANARY_PUSHNAME_SECRET"),
		[]byte("CANARY_BIZNAME_SECRET"),
		[]byte("CANARY_ADV_DETAILS_SECRET"),
		[]byte("whatsmeow_device"),
		[]byte("link_whatsapp_test_send"),
		[]byte(dbKeyHex),
	}
	checkNoPlaintext := func(phase string) {
		t.Helper()
		for _, path := range []string{dbPath, dbPath + "-wal"} {
			raw, rerr := os.ReadFile(path)
			if rerr != nil {
				continue
			}
			for _, c := range canaries {
				if bytes.Contains(raw, c) {
					t.Fatalf("%s: plaintext canary %q leaked in %s", phase, string(c), filepath.Base(path))
				}
			}
		}
	}
	checkNoPlaintext("while-open")

	if other, err := openSessionStore(ctx, dbPath, dbKeyHex); err == nil {
		_ = other.Close()
		t.Fatal("two processes could own the same session")
	}
	if err := st.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}
	rawDB, err := os.ReadFile(dbPath)
	if err != nil || len(rawDB) == 0 {
		t.Fatalf("expected non-empty encrypted db file, len=%d err=%v", len(rawDB), err)
	}
	checkNoPlaintext("after-close")

	// Opening with wrong key must fail closed without leaking secrets or corrupting the DB.
	if _, err := openSessionStore(ctx, dbPath, wrongKeyHex); err == nil {
		t.Fatal("expected openSessionStore with wrong key to fail")
	} else if err.Error() != string(ErrCodeDatabase) {
		t.Fatalf("unexpected wrong-key error %q", err.Error())
	}

	// Opening directly without XTS encryption must fail.
	plainDB, err := driver.Open("file:" + filepath.ToSlash(dbPath))
	if err == nil {
		var cnt int
		qerr := plainDB.QueryRowContext(ctx, "SELECT count(*) FROM sqlite_master").Scan(&cnt)
		_ = plainDB.Close()
		if qerr == nil {
			t.Fatal("expected unencrypted SQLite read of encrypted DB to fail")
		}
	}

	// Reopening with the right key must succeed, preserve the paired device, and
	// convert interrupted in_flight test sends to uncertain.
	reopened, err := openSessionStore(ctx, dbPath, dbKeyHex)
	if err != nil {
		t.Fatalf("reopen with right key failed: %v", err)
	}
	defer reopened.Close()

	devices, err := reopened.GetAllDevices(ctx)
	if err != nil {
		t.Fatalf("GetAllDevices: %v", err)
	}
	if len(devices) != 1 || devices[0].GetJID() != jid || devices[0].GetLID() != lid {
		t.Fatalf("reopened devices mismatch: got %d devices", len(devices))
	}

	gotState, ok, err := reopened.GetTestSend(ctx, recMAC)
	if err != nil || !ok {
		t.Fatalf("GetTestSend after reopen: ok=%v err=%v", ok, err)
	}
	if gotState != TestSendUncertain {
		t.Fatalf("in_flight recovery state = %q, want %q", gotState, TestSendUncertain)
	}
	last, err := reopened.LastTestSend(ctx)
	if err != nil || last != TestSendUncertain {
		t.Fatalf("LastTestSend = %q, err=%v; want uncertain", last, err)
	}

	// Verify monotonic receipt upgrades (uncertain -> delivered -> read, never downgraded).
	if err := reopened.UpgradeTestSendReceipt(ctx, recMAC, TestSendDelivered); err != nil {
		t.Fatalf("UpgradeTestSendReceipt delivered: %v", err)
	}
	if got, _, _ := reopened.GetTestSend(ctx, recMAC); got != TestSendDelivered {
		t.Fatalf("state after delivered = %q, want delivered", got)
	}
	if err := reopened.UpgradeTestSendReceipt(ctx, recMAC, TestSendRead); err != nil {
		t.Fatalf("UpgradeTestSendReceipt read: %v", err)
	}
	if got, _, _ := reopened.GetTestSend(ctx, recMAC); got != TestSendRead {
		t.Fatalf("state after read = %q, want read", got)
	}
	if err := reopened.UpgradeTestSendReceipt(ctx, recMAC, TestSendDelivered); err != nil {
		t.Fatalf("UpgradeTestSendReceipt downgrade attempt: %v", err)
	}
	if got, _, _ := reopened.GetTestSend(ctx, recMAC); got != TestSendRead {
		t.Fatalf("read state was downgraded to %q", got)
	}
}

func TestStoreAndSocketPermissionAdversarial(t *testing.T) {
	ctx := context.Background()
	dbKeyHex := randomHex32(t)

	t.Run("loose_db_dir", func(t *testing.T) {
		dir := filepath.Join(t.TempDir(), "loose")
		if err := os.Mkdir(dir, 0o755); err != nil {
			t.Fatal(err)
		}
		if err := os.Chmod(dir, 0o755); err != nil {
			t.Fatal(err)
		}
		_, err := openSessionStore(ctx, filepath.Join(dir, "session.db"), dbKeyHex)
		if err == nil || err.Error() != string(ErrCodeInvalidPermissions) {
			t.Fatalf("expected invalid_permissions, got %v", err)
		}
	})

	t.Run("symlink_db_dir", func(t *testing.T) {
		base := t.TempDir()
		realDir := filepath.Join(base, "real")
		if err := os.Mkdir(realDir, 0o700); err != nil {
			t.Fatal(err)
		}
		linkDir := filepath.Join(base, "link")
		if err := os.Symlink(realDir, linkDir); err != nil {
			t.Fatal(err)
		}
		_, err := openSessionStore(ctx, filepath.Join(linkDir, "session.db"), dbKeyHex)
		if err == nil || err.Error() != string(ErrCodeInvalidPermissions) {
			t.Fatalf("expected invalid_permissions for symlink dir, got %v", err)
		}
	})

	t.Run("loose_db_file", func(t *testing.T) {
		dir := filepath.Join(t.TempDir(), "priv")
		if err := os.Mkdir(dir, 0o700); err != nil {
			t.Fatal(err)
		}
		dbPath := filepath.Join(dir, "session.db")
		if err := os.WriteFile(dbPath, nil, 0o644); err != nil {
			t.Fatal(err)
		}
		if err := os.Chmod(dbPath, 0o644); err != nil {
			t.Fatal(err)
		}
		_, err := openSessionStore(ctx, dbPath, dbKeyHex)
		if err == nil || err.Error() != string(ErrCodeInvalidPermissions) {
			t.Fatalf("expected invalid_permissions for 0644 db file, got %v", err)
		}
	})

	t.Run("symlink_db_file", func(t *testing.T) {
		dir := filepath.Join(t.TempDir(), "priv")
		if err := os.Mkdir(dir, 0o700); err != nil {
			t.Fatal(err)
		}
		target := filepath.Join(dir, "real.db")
		if err := os.WriteFile(target, nil, 0o600); err != nil {
			t.Fatal(err)
		}
		link := filepath.Join(dir, "session.db")
		if err := os.Symlink(target, link); err != nil {
			t.Fatal(err)
		}
		_, err := openSessionStore(ctx, link, dbKeyHex)
		if err == nil || err.Error() != string(ErrCodeInvalidPermissions) {
			t.Fatalf("expected invalid_permissions for symlink db file, got %v", err)
		}
	})

	t.Run("loose_wal_sidecar", func(t *testing.T) {
		dir := filepath.Join(t.TempDir(), "priv")
		if err := os.Mkdir(dir, 0o700); err != nil {
			t.Fatal(err)
		}
		dbPath := filepath.Join(dir, "session.db")
		if err := os.WriteFile(dbPath, nil, 0o600); err != nil {
			t.Fatal(err)
		}
		walPath := dbPath + "-wal"
		if err := os.WriteFile(walPath, nil, 0o640); err != nil {
			t.Fatal(err)
		}
		if err := os.Chmod(walPath, 0o640); err != nil {
			t.Fatal(err)
		}
		_, err := openSessionStore(ctx, dbPath, dbKeyHex)
		if err == nil || err.Error() != string(ErrCodeInvalidPermissions) {
			t.Fatalf("expected invalid_permissions for loose wal, got %v", err)
		}
	})

	t.Run("socket_path_regular_file_not_unlinked", func(t *testing.T) {
		dir := filepath.Join(t.TempDir(), "run")
		if err := os.Mkdir(dir, 0o700); err != nil {
			t.Fatal(err)
		}
		regFile := filepath.Join(dir, "control.sock")
		if err := os.WriteFile(regFile, []byte("precious"), 0o600); err != nil {
			t.Fatal(err)
		}
		err := prepareSocketPath(regFile)
		if err == nil || err.Error() != string(ErrCodeInvalidPermissions) {
			t.Fatalf("expected invalid_permissions for regular file at socket path, got %v", err)
		}
		got, rerr := os.ReadFile(regFile)
		if rerr != nil || string(got) != "precious" {
			t.Fatalf("regular file at socket path was modified or removed: %q %v", got, rerr)
		}
	})

	t.Run("socket_path_symlink_not_unlinked", func(t *testing.T) {
		dir := filepath.Join(t.TempDir(), "run")
		if err := os.Mkdir(dir, 0o700); err != nil {
			t.Fatal(err)
		}
		victim := filepath.Join(dir, "victim")
		if err := os.WriteFile(victim, []byte("keep"), 0o600); err != nil {
			t.Fatal(err)
		}
		sockLink := filepath.Join(dir, "control.sock")
		if err := os.Symlink(victim, sockLink); err != nil {
			t.Fatal(err)
		}
		err := prepareSocketPath(sockLink)
		if err == nil || err.Error() != string(ErrCodeInvalidPermissions) {
			t.Fatalf("expected invalid_permissions for symlink socket, got %v", err)
		}
		if _, err := os.Lstat(sockLink); err != nil {
			t.Fatalf("symlink was unexpectedly removed: %v", err)
		}
	})

	t.Run("socket_dir_loose", func(t *testing.T) {
		dir := filepath.Join(t.TempDir(), "run")
		if err := os.Mkdir(dir, 0o755); err != nil {
			t.Fatal(err)
		}
		if err := os.Chmod(dir, 0o755); err != nil {
			t.Fatal(err)
		}
		err := prepareSocketPath(filepath.Join(dir, "control.sock"))
		if err == nil || err.Error() != string(ErrCodeInvalidPermissions) {
			t.Fatalf("expected invalid_permissions for 0755 socket dir, got %v", err)
		}
	})
}
