package main

import (
	"errors"
	"flag"
	"fmt"
	"net/http"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

const backupUsage = "usage: link-callsvc backup record --outcome ok|failed [--at <RFC 3339 time>] [--size <bytes>] [--duration <seconds>] [--socket <path>]"

// runBackup records one Proxmox backup of the container, for the apps'
// server page (GET /v1/backups). The vzdump hook on the node runs it in the
// container (deploy/pve-backup-hook.sh).
func runBackup(args []string) error {
	sock, req, err := backupRequest(args)
	if err != nil {
		return err
	}
	var b contract.Backup
	if err := adminDo(sock, http.MethodPost, contract.PathAdminBackups, req, &b); err != nil {
		return err
	}
	fmt.Printf("backup recorded: outcome=%s at=%s size_bytes=%d duration_s=%d\n", b.Outcome, b.At.Format(time.RFC3339), b.SizeBytes, b.DurationS)
	return nil
}

// backupRequest parses `backup record`'s arguments.
func backupRequest(args []string) (string, contract.AdminRecordBackupRequest, error) {
	var req contract.AdminRecordBackupRequest
	if len(args) < 1 || args[0] != "record" {
		return "", req, errors.New(backupUsage)
	}
	fs := flag.NewFlagSet("backup record", flag.ContinueOnError)
	sock := fs.String("socket", envOr("LINK_ADMIN_SOCKET", contract.DefaultAdminSocket), "Admin socket path")
	outcome := fs.String("outcome", "", "How the backup ended: ok or failed")
	at := fs.String("at", "", "When the backup ended (RFC 3339); default now")
	fs.Int64Var(&req.SizeBytes, "size", 0, "The backup's size in bytes, when known")
	fs.IntVar(&req.DurationS, "duration", 0, "How long the backup took in seconds, when known")
	if err := fs.Parse(args[1:]); err != nil {
		return "", req, err
	}
	if fs.NArg() != 0 {
		return "", req, errors.New(backupUsage)
	}
	req.Outcome = contract.BackupOutcome(*outcome)
	if req.Outcome != contract.BackupOK && req.Outcome != contract.BackupFailed {
		return "", req, errors.New("--outcome must be ok or failed")
	}
	if *at != "" {
		t, err := time.Parse(time.RFC3339, *at)
		if err != nil {
			return "", req, errors.New("--at must be an RFC 3339 time such as 2026-12-15T03:12:40+01:00")
		}
		req.At = &t
	}
	if req.SizeBytes < 0 || req.SizeBytes > contract.MaxBackupBytes {
		return "", req, errors.New("--size out of range")
	}
	if req.DurationS < 0 || req.DurationS > contract.MaxBackupDurationS {
		return "", req, errors.New("--duration out of range")
	}
	return *sock, req, nil
}
