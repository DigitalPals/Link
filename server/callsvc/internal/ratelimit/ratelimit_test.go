package ratelimit

import (
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

func TestSlidingWindowAndPersistence(t *testing.T) {
	base := time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)
	limits := []contract.RateLimit{
		{Count: 2, Window: 10 * time.Second},
		{Count: 3, Window: time.Minute},
	}

	l := New(nil)
	if ok, _ := l.Allow("b", limits, base); !ok {
		t.Fatal("1st attempt should pass")
	}
	if ok, _ := l.Allow("b", limits, base.Add(time.Second)); !ok {
		t.Fatal("2nd attempt should pass")
	}
	ok, retry := l.Allow("b", limits, base.Add(2*time.Second))
	if ok {
		t.Fatal("3rd attempt inside 10s window should be denied")
	}
	if retry < 8*time.Second || retry > 9*time.Second {
		t.Fatalf("unexpected retryAfter: %v", retry)
	}

	// Snapshot and restore into a new limiter (simulating restart).
	snap := l.Snapshot(base.Add(2*time.Second), time.Hour)
	l2 := New(snap)
	if ok, _ := l2.Check("b", limits, base.Add(5*time.Second)); ok {
		t.Fatal("restored limiter should still deny inside 10s window")
	}

	// After 10s window passes, 3rd attempt passes, then 4th hits 1m limit.
	if ok, _ := l2.Allow("b", limits, base.Add(11*time.Second)); !ok {
		t.Fatal("3rd attempt after 10s should pass")
	}
	if ok, retry := l2.Allow("b", limits, base.Add(25*time.Second)); ok || retry < 35*time.Second {
		t.Fatalf("4th attempt should hit 1m window, got ok=%v retry=%v", ok, retry)
	}
}

func TestAllowMultiAtomicity(t *testing.T) {
	base := time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)
	l := New(nil)
	perDev := []contract.RateLimit{{Count: 5, Window: time.Minute}}
	global := []contract.RateLimit{{Count: 1, Window: time.Minute}}

	specs := []CheckSpec{
		{Bucket: "dev1", Limits: perDev},
		{Bucket: "global", Limits: global},
	}
	if ok, _ := l.AllowMulti(specs, base); !ok {
		t.Fatal("first AllowMulti should pass")
	}
	// Second call is blocked by global; dev1 must NOT be incremented.
	if ok, _ := l.AllowMulti(specs, base.Add(time.Second)); ok {
		t.Fatal("second AllowMulti should fail on global")
	}
	snap := l.Snapshot(base.Add(time.Second), time.Hour)
	if len(snap["dev1"]) != 1 {
		t.Fatalf("dev1 count mutated on denied AllowMulti: %d", len(snap["dev1"]))
	}
}
