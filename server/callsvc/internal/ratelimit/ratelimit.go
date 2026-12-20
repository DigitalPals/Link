package ratelimit

import (
	"math"
	"sort"
	"strings"
	"sync"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

// Limiter is a concurrency-safe sliding-window rate limiter whose buckets can
// be exported and restored so restarts do not reset limits.
type Limiter struct {
	mu      sync.Mutex
	buckets map[string][]int64 // bucket key -> sorted unix-nanosecond timestamps
}

// New returns an empty Limiter, optionally seeded from a persisted snapshot.
func New(initial map[string][]int64) *Limiter {
	l := &Limiter{buckets: make(map[string][]int64)}
	for k, ts := range initial {
		if len(ts) == 0 {
			continue
		}
		cp := make([]int64, len(ts))
		copy(cp, ts)
		l.buckets[k] = cp
	}
	return l
}

// Check reports whether bucket is currently under all limits at now.
// When denied, retryAfter is at least 1 second (rounded up).
func (l *Limiter) Check(bucket string, limits []contract.RateLimit, now time.Time) (allowed bool, retryAfter time.Duration) {
	l.mu.Lock()
	defer l.mu.Unlock()
	return l.checkLocked(bucket, limits, now)
}

// Record adds one event to bucket at now and prunes timestamps older than maxWindow.
func (l *Limiter) Record(bucket string, limits []contract.RateLimit, now time.Time) {
	l.mu.Lock()
	defer l.mu.Unlock()
	maxWin := maxWindow(limits)
	ts := prune(l.buckets[bucket], now.Add(-maxWin).UnixNano())
	ts = append(ts, now.UnixNano())
	l.buckets[bucket] = ts
}

// Allow checks all limits and, if allowed, records the event atomically.
func (l *Limiter) Allow(bucket string, limits []contract.RateLimit, now time.Time) (allowed bool, retryAfter time.Duration) {
	l.mu.Lock()
	defer l.mu.Unlock()
	ok, retry := l.checkLocked(bucket, limits, now)
	if !ok {
		return false, retry
	}
	maxWin := maxWindow(limits)
	ts := prune(l.buckets[bucket], now.Add(-maxWin).UnixNano())
	ts = append(ts, now.UnixNano())
	l.buckets[bucket] = ts
	return true, 0
}

// CheckMulti checks multiple (bucket, limits) pairs atomically without recording.
// If any pair is over limit, it returns false and the longest retryAfter.
func (l *Limiter) CheckMulti(checks []CheckSpec, now time.Time) (allowed bool, retryAfter time.Duration) {
	l.mu.Lock()
	defer l.mu.Unlock()
	var worst time.Duration
	for _, c := range checks {
		ok, retry := l.checkLocked(c.Bucket, c.Limits, now)
		if !ok && retry > worst {
			worst = retry
		}
	}
	if worst > 0 {
		return false, worst
	}
	return true, 0
}

// AllowMulti checks all pairs and, only if every pair is under limit, records
// one event in each pair atomically.
func (l *Limiter) AllowMulti(checks []CheckSpec, now time.Time) (allowed bool, retryAfter time.Duration) {
	l.mu.Lock()
	defer l.mu.Unlock()
	var worst time.Duration
	for _, c := range checks {
		ok, retry := l.checkLocked(c.Bucket, c.Limits, now)
		if !ok && retry > worst {
			worst = retry
		}
	}
	if worst > 0 {
		return false, worst
	}
	nowNS := now.UnixNano()
	for _, c := range checks {
		maxWin := maxWindow(c.Limits)
		ts := prune(l.buckets[c.Bucket], now.Add(-maxWin).UnixNano())
		ts = append(ts, nowNS)
		l.buckets[c.Bucket] = ts
	}
	return true, 0
}

// AllowCapped is Allow for a family of buckets (keys starting with prefix,
// such as one bucket per source address) that keeps at most maxBuckets
// buckets in all: past that, expired buckets go first, then non-limiting
// buckets (oldest newest-event first), and only if more than seven eighths
// of maxBuckets are actively rate-limited, the oldest limiting buckets.
func (l *Limiter) AllowCapped(bucket string, limits []contract.RateLimit, now time.Time, prefix string, maxBuckets int) (allowed bool, retryAfter time.Duration) {
	l.mu.Lock()
	defer l.mu.Unlock()
	ok, retry := l.checkLocked(bucket, limits, now)
	if !ok {
		return false, retry
	}
	maxWin := maxWindow(limits)
	ts := prune(l.buckets[bucket], now.Add(-maxWin).UnixNano())
	ts = append(ts, now.UnixNano())
	l.buckets[bucket] = ts
	if maxBuckets > 0 && len(l.buckets) > maxBuckets {
		l.evictLocked(prefix, maxBuckets-maxBuckets/8, limits, maxWin, now, bucket)
	}
	return true, 0
}

func (l *Limiter) evictLocked(prefix string, keep int, limits []contract.RateLimit, window time.Duration, now time.Time, protect string) {
	type entry struct {
		key      string
		newest   int64
		limiting bool
	}
	cutoff := now.Add(-window).UnixNano()
	var family []entry
	for k, ts := range l.buckets {
		if k == protect || !strings.HasPrefix(k, prefix) {
			continue
		}
		if len(ts) == 0 || ts[len(ts)-1] <= cutoff {
			delete(l.buckets, k)
			continue
		}
		ok, _ := l.checkLocked(k, limits, now)
		family = append(family, entry{key: k, newest: ts[len(ts)-1], limiting: !ok})
	}
	if len(family)+1 <= keep {
		return
	}
	sort.Slice(family, func(i, j int) bool {
		if family[i].limiting != family[j].limiting {
			return !family[i].limiting // evict non-limiting buckets first
		}
		return family[i].newest < family[j].newest
	})
	for _, e := range family[:len(family)+1-keep] {
		delete(l.buckets, e.key)
	}
}

// DropStale removes the buckets of a family (keys starting with prefix)
// without an event inside window: they no longer limit anything.
func (l *Limiter) DropStale(prefix string, window time.Duration, now time.Time) {
	l.mu.Lock()
	defer l.mu.Unlock()
	cutoff := now.Add(-window).UnixNano()
	for k, ts := range l.buckets {
		if strings.HasPrefix(k, prefix) && (len(ts) == 0 || ts[len(ts)-1] <= cutoff) {
			delete(l.buckets, k)
		}
	}
}

// Len returns the number of buckets (for tests).
func (l *Limiter) Len() int {
	l.mu.Lock()
	defer l.mu.Unlock()
	return len(l.buckets)
}

// CheckSpec pairs a bucket name with its sliding-window limits.
type CheckSpec struct {
	Bucket string
	Limits []contract.RateLimit
}

func (l *Limiter) checkLocked(bucket string, limits []contract.RateLimit, now time.Time) (bool, time.Duration) {
	if len(limits) == 0 {
		return true, 0
	}
	maxWin := maxWindow(limits)
	nowNS := now.UnixNano()
	ts := prune(l.buckets[bucket], now.Add(-maxWin).UnixNano())
	if len(ts) == 0 {
		delete(l.buckets, bucket)
	} else {
		l.buckets[bucket] = ts
	}

	var worst time.Duration
	for _, lim := range limits {
		cutoff := now.Add(-lim.Window).UnixNano()
		// Find first index >= cutoff.
		idx := 0
		for idx < len(ts) && ts[idx] <= cutoff {
			idx++
		}
		active := ts[idx:]
		if len(active) >= lim.Count {
			// Oldest event inside the window that keeps count >= lim.Count is
			// active[len(active)-lim.Count].
			oldestBlocking := active[len(active)-lim.Count]
			waitNS := (oldestBlocking + lim.Window.Nanoseconds()) - nowNS
			if waitNS < int64(time.Second) {
				waitNS = int64(time.Second)
			}
			wait := time.Duration(math.Ceil(float64(waitNS)/float64(time.Second))) * time.Second
			if wait > worst {
				worst = wait
			}
		}
	}
	if worst > 0 {
		return false, worst
	}
	return true, 0
}

// Snapshot returns a deep copy of non-empty buckets after pruning entries older
// than maxRetention.
func (l *Limiter) Snapshot(now time.Time, maxRetention time.Duration) map[string][]int64 {
	l.mu.Lock()
	defer l.mu.Unlock()
	cutoff := now.Add(-maxRetention).UnixNano()
	out := make(map[string][]int64, len(l.buckets))
	for k, ts := range l.buckets {
		pruned := prune(ts, cutoff)
		if len(pruned) == 0 {
			delete(l.buckets, k)
			continue
		}
		l.buckets[k] = pruned
		cp := make([]int64, len(pruned))
		copy(cp, pruned)
		out[k] = cp
	}
	return out
}

func maxWindow(limits []contract.RateLimit) time.Duration {
	var m time.Duration
	for _, l := range limits {
		if l.Window > m {
			m = l.Window
		}
	}
	return m
}

func prune(ts []int64, cutoff int64) []int64 {
	i := 0
	for i < len(ts) && ts[i] <= cutoff {
		i++
	}
	if i == 0 {
		return ts
	}
	if i == len(ts) {
		return nil
	}
	out := make([]int64, len(ts)-i)
	copy(out, ts[i:])
	return out
}
