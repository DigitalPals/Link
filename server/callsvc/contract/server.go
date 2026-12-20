package contract

import (
	"errors"
	"time"
)

// ---------------------------------------------------------------------------
// The server's own pages: restarts, app releases and backups
//
// The apps can request a restart of the call service
// and Asterisk, behind the phone's own fingerprint or screen-lock check
// (made in the app; the server can't verify it, as for Phones), refused
// while a call runs, with a notice to the other phones. Deploys and API
// keys stay off the apps (docs/server-settings.md).

// RestartTarget is what POST /v1/server/restart restarts.
type RestartTarget string

const (
	// RestartCallService restarts link-callsvc: it answers first, then
	// shuts down gracefully (state saved, streams closed) about
	// RestartCallServiceDelay later, and systemd starts it again.
	RestartCallService RestartTarget = "callsvc"
	// RestartAsterisk asks Asterisk for `core restart gracefully` over its
	// local control socket.
	RestartAsterisk RestartTarget = "asterisk"
)

// AllRestartTargets lists every RestartTarget.
var AllRestartTargets = []RestartTarget{RestartCallService, RestartAsterisk}

// Restart rules.
const (
	// RestartMinInterval: a restart request within this long of the last
	// accepted one is 429 restart_too_soon.
	RestartMinInterval = 60 * time.Second
	// RestartCallServiceDelay: how long after its 202 the call service
	// starts its graceful shutdown.
	RestartCallServiceDelay = time.Second
)

// RestartRequest is POST /v1/server/restart.
type RestartRequest struct {
	Target RestartTarget `json:"target"`
}

// Validate checks the target: invalid_field "target" when it isn't one.
func (r RestartRequest) Validate() *FieldError {
	if !containsValue(AllRestartTargets, r.Target) {
		return fieldErr(ErrInvalidField, "target")
	}
	return nil
}

// RestartResponse is the 202 answer: what restarts, and when the request
// was accepted.
type RestartResponse struct {
	Target RestartTarget `json:"target"`
	At     time.Time     `json:"at"`
}

// ---------------------------------------------------------------------------
// App releases (GET /v1/releases)

// Release is a published app release as the apps' server page shows it.
type Release struct {
	VersionName string    `json:"version_name"`
	VersionCode int       `json:"version_code"`
	PublishedAt time.Time `json:"published_at"`
	SizeBytes   int64     `json:"size_bytes"`
}

// ReleasesResponse is GET /v1/releases: the Link app's Android release
// (GET /v1/app/android) and the Link Gateway's (the one the paired Pixel
// is offered), each null while none is published. The running versions
// are in GET /v1/status.
type ReleasesResponse struct {
	Android *Release `json:"android"`
	Gateway *Release `json:"gateway"`
}

// ReleaseOf is the summary of a published release.
func ReleaseOf(r AndroidAppRelease) *Release {
	return &Release{VersionName: r.VersionName, VersionCode: r.VersionCode, PublishedAt: r.PublishedAt.UTC(), SizeBytes: r.SizeBytes}
}

// Validate checks every release present.
func (r ReleasesResponse) Validate() *FieldError {
	for name, rel := range map[string]*Release{"android": r.Android, "gateway": r.Gateway} {
		if rel == nil {
			continue
		}
		if rel.VersionCode < 1 || !validText(rel.VersionName, MaxAndroidVersionNameLength) ||
			rel.SizeBytes < 1 || rel.SizeBytes > MaxAndroidAPKBytes || rel.PublishedAt.IsZero() {
			return fieldErr(ErrInvalidField, name)
		}
	}
	return nil
}

// ---------------------------------------------------------------------------
// Backups (GET /v1/backups)
//
// The container can't see Proxmox's backups, so Proxmox tells it: a vzdump
// hook on the node (deploy/pve-backup-hook.sh) runs `link-callsvc backup
// record` in the container at the end of each backup of it, which posts
// PathAdminBackups on the admin socket.

// BackupOutcome is how a backup ended.
type BackupOutcome string

const (
	BackupOK     BackupOutcome = "ok"
	BackupFailed BackupOutcome = "failed"
)

// AllBackupOutcomes lists every BackupOutcome.
var AllBackupOutcomes = []BackupOutcome{BackupOK, BackupFailed}

// Backup limits.
const (
	MaxRecentBackups = 10
	// MaxBackupBytes and MaxBackupDurationS bound what a hook may report.
	MaxBackupBytes     = int64(1) << 40
	MaxBackupDurationS = 7 * 24 * 3600
	// BackupFutureSlack: a backup may end at most this far after the
	// container's clock.
	BackupFutureSlack = 5 * time.Minute
)

// Backup is one recorded backup: when it ended, how, and, when the hook
// knows them, its size and how long it took.
type Backup struct {
	At        time.Time     `json:"at"`
	Outcome   BackupOutcome `json:"outcome"`
	SizeBytes int64         `json:"size_bytes,omitempty"`
	DurationS int           `json:"duration_s,omitempty"`
}

// Valid reports whether b is a backup the server could have recorded.
func (b Backup) Valid() bool {
	return !b.At.IsZero() && containsValue(AllBackupOutcomes, b.Outcome) &&
		b.SizeBytes >= 0 && b.SizeBytes <= MaxBackupBytes && b.DurationS >= 0 && b.DurationS <= MaxBackupDurationS
}

// BackupsResponse is GET /v1/backups. Last is the newest backup that
// succeeded, kept even after it left Recent; Recent is the newest
// MaxRecentBackups of any outcome, newest first.
type BackupsResponse struct {
	Last   *Backup  `json:"last"`
	Recent []Backup `json:"recent"`
}

// Validate checks the page: valid backups, a successful last, recent
// newest first.
func (r BackupsResponse) Validate() *FieldError {
	if r.Last != nil && (!r.Last.Valid() || r.Last.Outcome != BackupOK) {
		return fieldErr(ErrInvalidField, "last")
	}
	if r.Recent == nil || len(r.Recent) > MaxRecentBackups {
		return fieldErr(ErrInvalidField, "recent")
	}
	for i, b := range r.Recent {
		if !b.Valid() || i > 0 && b.At.After(r.Recent[i-1].At) {
			return fieldErr(ErrInvalidField, "recent")
		}
	}
	return nil
}

// PathAdminBackups (POST, on the admin socket only) records one backup:
// the body is AdminRecordBackupRequest, the 201 answer the Backup as
// stored. It is used by `link-callsvc backup record`. Go-only: not in
// AdminPaths or OpenAPI, like PathAdminWorkerToken.
const PathAdminBackups = "/admin/v1/backups"

// AdminRecordBackupRequest is POST PathAdminBackups. A missing At is now.
type AdminRecordBackupRequest struct {
	At        *time.Time    `json:"at,omitempty"`
	Outcome   BackupOutcome `json:"outcome"`
	SizeBytes int64         `json:"size_bytes,omitempty"`
	DurationS int           `json:"duration_s,omitempty"`
}

// Backup returns the backup the request records at now.
func (r AdminRecordBackupRequest) Backup(now time.Time) (Backup, error) {
	at := now
	if r.At != nil {
		at = *r.At
	}
	b := Backup{At: at.UTC().Truncate(time.Second), Outcome: r.Outcome, SizeBytes: r.SizeBytes, DurationS: r.DurationS}
	switch {
	case !containsValue(AllBackupOutcomes, r.Outcome):
		return Backup{}, errors.New("outcome must be ok or failed")
	case b.SizeBytes < 0 || b.SizeBytes > MaxBackupBytes:
		return Backup{}, errors.New("size_bytes out of range")
	case b.DurationS < 0 || b.DurationS > MaxBackupDurationS:
		return Backup{}, errors.New("duration_s out of range")
	case b.At.After(now.Add(BackupFutureSlack)) || b.At.Before(now.AddDate(-1, 0, 0)):
		return Backup{}, errors.New("at must be within the last year and not in the future")
	}
	return b, nil
}
