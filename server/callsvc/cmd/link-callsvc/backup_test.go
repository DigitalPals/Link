package main

import (
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

func TestBackupRecordArguments(t *testing.T) {
	sock, req, err := backupRequest([]string{"record", "--outcome", "ok", "--at", "2026-12-15T03:12:40+01:00",
		"--size", "1073741824", "--duration", "95", "--socket", "/tmp/admin.sock"})
	if err != nil {
		t.Fatal(err)
	}
	if sock != "/tmp/admin.sock" || req.Outcome != contract.BackupOK || req.SizeBytes != 1<<30 || req.DurationS != 95 ||
		req.At == nil || !req.At.Equal(time.Date(2026, 12, 15, 2, 12, 40, 0, time.UTC)) {
		t.Errorf("parsed %s %+v", sock, req)
	}
	if _, req, err := backupRequest([]string{"record", "--outcome", "failed"}); err != nil || req.At != nil || req.Outcome != contract.BackupFailed {
		t.Errorf("failed, now: %+v %v", req, err)
	}
	for _, args := range [][]string{
		nil,
		{"list"},
		{"record"},
		{"record", "--outcome", "maybe"},
		{"record", "--outcome", "ok", "--at", "yesterday"},
		{"record", "--outcome", "ok", "--size", "-1"},
		{"record", "--outcome", "ok", "--duration", "99999999"},
		{"record", "--outcome", "ok", "extra"},
	} {
		if _, _, err := backupRequest(args); err == nil {
			t.Errorf("%q accepted", args)
		}
	}
}
