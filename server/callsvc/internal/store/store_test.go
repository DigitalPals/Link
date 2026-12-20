package store

import (
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

func TestOpenSaveReopenAndViews(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "state")
	fs, st, err := Open(dir)
	if err != nil {
		t.Fatalf("Open: %v", err)
	}
	if !fs.Writable() {
		t.Fatal("expected store writable")
	}

	now := time.Date(2026, 12, 10, 21, 0, 0, 0, time.UTC)
	devID := contract.NewDeviceID()
	callID := contract.NewCallID()
	ringExp := now.Add(contract.RingTimeout)

	st.Devices[devID] = &Device{
		ID:           devID,
		Name:         "iPhone Duo",
		Platform:     contract.PlatformIOS,
		Enabled:      true,
		AppVersion:   "0.1.0",
		CreatedAt:    now,
		APITokenHash: contract.HashSecret(contract.NewAPIToken()),
	}
	st.Calls[callID] = &Call{
		ID:            callID,
		Version:       1,
		Direction:     contract.DirectionInbound,
		State:         contract.StateRinging,
		Remote:        contract.RemoteParty{Number: "+31612345678", Presentation: contract.PresentationAllowed},
		Devices:       map[contract.DeviceID]contract.DeviceCallState{devID: contract.DeviceRinging},
		PushedDevices: []contract.DeviceID{devID},
		CreatedAt:     now,
		RingExpiresAt: &ringExp,
	}
	if err := fs.Save(st); err != nil {
		t.Fatalf("Save: %v", err)
	}

	if fi, err := os.Stat(dir); err != nil || fi.Mode().Perm() != 0o700 {
		t.Fatalf("dir mode = %v, err = %v", fi.Mode().Perm(), err)
	}
	if fi, err := os.Stat(filepath.Join(dir, "state.json")); err != nil || fi.Mode().Perm() != 0o600 {
		t.Fatalf("state.json mode = %v, err = %v", fi.Mode().Perm(), err)
	}

	_, st2, err := Open(dir)
	if err != nil {
		t.Fatalf("Reopen: %v", err)
	}
	c2 := st2.Calls[callID]
	if c2 == nil {
		t.Fatal("call lost across reopen")
	}
	v, ok := c2.ViewFor(devID)
	if !ok {
		t.Fatal("ViewFor missing device")
	}
	if fe := v.Validate(); fe != nil {
		t.Fatalf("CallView invalid: %v", fe)
	}
	av := c2.AdminView()
	if av.RemoteRedacted != "+31*******78" {
		t.Fatalf("AdminView.RemoteRedacted = %q, want +31*******78", av.RemoteRedacted)
	}
}

func TestOpenFiltersNullEntriesWithoutPanicking(t *testing.T) {
	dir := t.TempDir()
	raw := `{"version":1,"devices":{"d1":null},"calls":{"c1":null},"sms":[null],"enrollment_codes":[null],"idempotency":{"k1":null},"sms_idempotency":{"s1":null}}`
	if err := os.WriteFile(filepath.Join(dir, "state.json"), []byte(raw), 0o600); err != nil {
		t.Fatal(err)
	}
	_, st, err := Open(dir)
	if err != nil {
		t.Fatalf("Open with null entries: %v", err)
	}
	if len(st.Devices) != 0 || len(st.Calls) != 0 || len(st.SMS) != 0 || len(st.EnrollmentCodes) != 0 {
		t.Fatalf("expected null entries to be filtered, got %+v", st)
	}
}
