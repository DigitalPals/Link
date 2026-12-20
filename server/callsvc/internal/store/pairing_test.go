package store

import (
	"os"
	"path/filepath"
	"testing"
)

func TestPairingOnlyPristineDirectoryAllowsSetup(t *testing.T) {
	for name, content := range map[string]string{"state.json": `{"version":1,"devices":{}}`, "tls.crt": "existing installation", "history.json": `{"version":1}`} {
		dir := t.TempDir()
		if err := os.WriteFile(filepath.Join(dir, name), []byte(content), 0600); err != nil {
			t.Fatal(err)
		}
		_, st, err := Open(dir)
		if err != nil {
			t.Fatal(err)
		}
		if !st.Pairing.SetupUntil.IsZero() {
			t.Errorf("%s allowed an anonymous first phone", name)
		}
	}
}

func TestConsoleInstallationPermanentlyClosesPINClaim(t *testing.T) {
	for _, upgrade := range []bool{false, true} {
		dir := t.TempDir()
		if upgrade {
			if _, st, err := Open(dir); err != nil || st.Pairing.SetupUntil.IsZero() {
				t.Fatalf("missing legacy window: %v", err)
			}
		}
		if _, st, err := OpenForService(dir, true); err != nil || !st.Pairing.SetupUntil.IsZero() {
			t.Fatalf("setup window open on console installation: %v", err)
		}
		if _, st, err := Open(dir); err != nil || !st.Pairing.SetupUntil.IsZero() {
			t.Fatalf("setup reopened after rollback: %v", err)
		}
	}
}
