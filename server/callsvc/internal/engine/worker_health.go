package engine

import (
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

const (
	defaultWorkerHeartbeatTimeout = 2 * time.Minute
	defaultWorkerPollGrace        = 2 * time.Minute
	defaultWorkerJobOverdueAfter  = 10 * time.Minute
)

// workerHealth holds in-memory liveness state for the local transcription
// worker (the AI guest). All fields are protected by Engine.mu.
type workerHealth struct {
	seen             bool
	heartbeatCapable bool
	lastSeen         time.Time
	inClaimCount     int
	claimStartedAt   time.Time
	claimWait        time.Duration
	state            string
	jobID            contract.JobID
	stateSince       time.Time

	stalled       bool
	stalledReason string
}

func (c *Config) applyWorkerHealthDefaults() {
	if c.WorkerHeartbeatTimeout <= 0 {
		c.WorkerHeartbeatTimeout = defaultWorkerHeartbeatTimeout
	}
	if c.WorkerPollGrace <= 0 {
		c.WorkerPollGrace = defaultWorkerPollGrace
	}
	if c.WorkerJobOverdueAfter <= 0 {
		c.WorkerJobOverdueAfter = defaultWorkerJobOverdueAfter
	}
}

// WorkerClaimStart records that an authenticated worker opened a claim
// long-poll with duration wait. heartbeatCapable is true when the worker
// advertised X-Link-Worker-Heartbeat: 1.
func (e *Engine) WorkerClaimStart(wait time.Duration, heartbeatCapable bool) {
	e.mu.Lock()
	now := e.now()
	w := &e.workerHealth
	w.seen = true
	// A restarted worker may be an older version without heartbeats.
	w.heartbeatCapable = heartbeatCapable
	w.lastSeen = now
	w.inClaimCount++
	w.claimStartedAt = now
	w.claimWait = wait
	if w.state != contract.WorkerStateIdle || w.jobID != "" {
		w.state = contract.WorkerStateIdle
		w.jobID = ""
		w.stateSince = now
	}
	recovered := e.updateWorkerDiagLocked(now)
	e.mu.Unlock()
	if recovered {
		e.checkAI()
	}
}

// WorkerClaimEnd records that a claim long-poll completed. ok is false when
// the worker's HTTP request was cancelled before returning.
func (e *Engine) WorkerClaimEnd(job *contract.WorkerJob, ok bool) {
	e.mu.Lock()
	now := e.now()
	w := &e.workerHealth
	if w.inClaimCount > 0 {
		w.inClaimCount--
	}
	if ok {
		w.lastSeen = now
	}
	if job != nil {
		w.seen = true
		w.state = contract.WorkerStateBusy
		w.jobID = job.JobID
		w.stateSince = now
	}
	recovered := e.updateWorkerDiagLocked(now)
	e.mu.Unlock()
	if recovered {
		e.checkAI()
	}
}

// WorkerHeartbeat records an authenticated private heartbeat from the
// transcription worker (/v1/worker/heartbeat).
func (e *Engine) WorkerHeartbeat(state string, jobID contract.JobID) {
	e.mu.Lock()
	now := e.now()
	w := &e.workerHealth
	w.seen = true
	w.heartbeatCapable = true
	w.lastSeen = now
	if w.state != state || w.jobID != jobID {
		w.state = state
		w.jobID = jobID
		w.stateSince = now
	}
	recovered := e.updateWorkerDiagLocked(now)
	e.mu.Unlock()
	if recovered {
		e.checkAI()
	}
}

// WorkerJobActivity records authenticated worker activity on jobID (audio
// download with finished=false, or result/fail completion with finished=true).
func (e *Engine) WorkerJobActivity(jobID contract.JobID, finished bool) {
	e.mu.Lock()
	now := e.now()
	w := &e.workerHealth
	w.seen = true
	w.lastSeen = now
	if finished {
		if w.jobID == jobID {
			w.state = contract.WorkerStateIdle
			w.jobID = ""
			w.stateSince = now
		}
	} else if w.state != contract.WorkerStateBusy || w.jobID != jobID {
		w.state = contract.WorkerStateBusy
		w.jobID = jobID
		w.stateSince = now
	}
	recovered := e.updateWorkerDiagLocked(now)
	e.mu.Unlock()
	if recovered {
		e.checkAI()
	}
}

// workerAliveLocked reports whether a previously seen worker is still live at
// now, accounting for open long-poll wait_s, busy heartbeats, and legacy
// worker leases. Caller holds e.mu (read or write).
func (e *Engine) workerAliveLocked(now time.Time) bool {
	w := &e.workerHealth
	if !w.seen {
		return false
	}
	if w.inClaimCount > 0 {
		if now.Before(w.claimStartedAt.Add(w.claimWait + e.cfg.WorkerPollGrace)) {
			return true
		}
		if w.heartbeatCapable && now.Sub(w.lastSeen) < e.cfg.WorkerHeartbeatTimeout {
			return true
		}
	}
	if w.state == contract.WorkerStateBusy {
		if w.heartbeatCapable {
			return now.Sub(w.lastSeen) < e.cfg.WorkerHeartbeatTimeout
		}
		// Legacy worker without heartbeats: respect the active job's lease.
		if j := e.state.TranscriptJobs[w.jobID]; j != nil && j.LeaseExpiresAt != nil && now.Before(*j.LeaseExpiresAt) {
			return true
		}
		return now.Sub(w.lastSeen) < e.cfg.WorkerPollGrace
	}
	return now.Sub(w.lastSeen) < e.cfg.WorkerPollGrace
}

// transcriptionStalledLocked reports whether transcription needs attention at
// now and a fixed privacy-safe diagnostic reason. It distinguishes active busy
// processing (with queued work waiting its turn) from crashed workers,
// orphaned leases, expired leases, and genuinely stuck jobs, while avoiding
// false alarms when no worker is configured or transcripts are idle/off.
// Caller holds e.mu (read or write).
func (e *Engine) transcriptionStalledLocked(now time.Time) (bool, string) {
	w := &e.workerHealth
	activeLeasedJobs := 0

	for _, j := range e.state.TranscriptJobs {
		if j.LeaseExpiresAt == nil {
			continue
		}
		if !now.Before(*j.LeaseExpiresAt) {
			return true, "lease_expired"
		}
		// Active, unexpired lease.
		if w.seen && w.heartbeatCapable {
			if !e.workerAliveLocked(now) {
				return true, "worker_heartbeat_lost"
			}
			if w.state == contract.WorkerStateBusy && w.jobID == j.ID {
				activeLeasedJobs++
				continue
			}
			leaseStart := j.LeaseExpiresAt.Add(-contract.WorkerLeaseDuration)
			if now.Sub(w.stateSince) >= e.cfg.WorkerHeartbeatTimeout || now.Sub(leaseStart) >= e.cfg.WorkerHeartbeatTimeout {
				return true, "orphaned_lease"
			}
			activeLeasedJobs++
			continue
		}
		// Legacy worker (no heartbeats) or direct engine test claim:
		// respect the unexpired job lease.
		activeLeasedJobs++
	}

	for _, j := range e.state.TranscriptJobs {
		if j.LeaseExpiresAt != nil {
			continue
		}
		due := j.QueuedAt
		if j.NotBefore != nil && j.NotBefore.After(due) {
			due = *j.NotBefore
		}
		if now.Sub(due) >= e.cfg.WorkerJobOverdueAfter && activeLeasedJobs == 0 {
			return true, "job_overdue"
		}
	}

	if e.state.WorkerTokenHash != "" && w.seen && (e.state.Settings.Transcripts.Enabled || len(e.state.TranscriptJobs) > 0) {
		if !e.workerAliveLocked(now) {
			return true, "worker_offline"
		}
	}
	return false, ""
}

// updateWorkerDiagLocked records structured transition logs whenever
// transcription monitoring enters a stall, changes reason, or recovers.
// It returns true when transitioning from stalled to healthy.
// Caller holds e.mu (write).
func (e *Engine) updateWorkerDiagLocked(now time.Time) bool {
	w := &e.workerHealth
	stalled, reason := e.transcriptionStalledLocked(now)
	stateLabel := w.state
	if stateLabel == "" {
		stateLabel = "unknown"
	}
	if stalled {
		if !w.stalled || w.stalledReason != reason {
			e.log.Warn("transcription monitoring detected issue",
				"worker_health_reason", reason,
				"worker_state", stateLabel,
				"worker_heartbeat_capable", w.heartbeatCapable,
				"worker_pending_jobs", len(e.state.TranscriptJobs),
			)
			w.stalled = true
			w.stalledReason = reason
		}
		return false
	}
	if w.stalled {
		e.log.Info("transcription monitoring recovered",
			"worker_health_reason", "recovered",
			"worker_state", stateLabel,
			"worker_heartbeat_capable", w.heartbeatCapable,
			"worker_pending_jobs", len(e.state.TranscriptJobs),
		)
		w.stalled = false
		w.stalledReason = ""
		return true
	}
	return false
}
