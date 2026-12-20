package contract

import (
	"bytes"
	"encoding/json"
	"os"
	"reflect"
	"testing"
	"time"
	_ "time/tzdata" // Europe/Amsterdam without the system's zoneinfo
)

// recentsFoldingFile holds the FoldHistory vectors. The Kotlin and Swift
// ports read the same file.
const recentsFoldingFile = "testdata/recents_folding.json"

type recentsFoldingCase struct {
	About   string            `json:"about"`
	Entries []json.RawMessage `json:"entries"`
	Groups  [][]CallID        `json:"groups"`
}

func TestFoldHistory(t *testing.T) {
	b, err := os.ReadFile(recentsFoldingFile)
	if err != nil {
		t.Fatal(err)
	}
	dec := json.NewDecoder(bytes.NewReader(b))
	dec.DisallowUnknownFields()
	var file struct {
		Description string               `json:"description"`
		TimeZone    string               `json:"time_zone"`
		Cases       []recentsFoldingCase `json:"cases"`
	}
	if err := dec.Decode(&file); err != nil {
		t.Fatalf("%s: %v", recentsFoldingFile, err)
	}
	if file.Description == "" {
		t.Errorf("no description")
	}
	loc, err := time.LoadLocation(file.TimeZone)
	if err != nil {
		t.Fatal(err)
	}
	folded := 0
	seen := map[string]bool{}
	for _, c := range file.Cases {
		if c.About == "" || seen[c.About] {
			t.Errorf("case %q: about missing or repeated", c.About)
		}
		seen[c.About] = true
		entries := make([]HistoryEntry, len(c.Entries))
		var ids []CallID
		for i, raw := range c.Entries {
			entries[i] = decodeHistoryEntryStrictly(t, c.About, raw)
			h := entries[i]
			if fe := h.Validate(); fe != nil {
				t.Errorf("%s: entry %d invalid: %v", c.About, i, fe)
			}
			if i > 0 && !HistoryNewer(entries[i-1].StartedAt, entries[i-1].CallID, h.StartedAt, h.CallID) {
				t.Errorf("%s: entries %d and %d are not in the history order", c.About, i-1, i)
			}
			ids = append(ids, h.CallID)
		}
		// The groups hold every call id once, in order.
		var flat []CallID
		for _, g := range c.Groups {
			if len(g) == 0 {
				t.Errorf("%s: empty group", c.About)
			}
			if len(g) > 1 {
				folded++
			}
			flat = append(flat, g...)
		}
		if !reflect.DeepEqual(flat, ids) {
			t.Errorf("%s: groups %v do not hold the entries' ids %v in order", c.About, c.Groups, ids)
		}
		if c.Groups == nil {
			t.Errorf("%s: groups missing", c.About)
			continue
		}
		if got := FoldHistory(entries, loc); !reflect.DeepEqual(got, c.Groups) {
			t.Errorf("%s: FoldHistory = %v, want %v", c.About, got, c.Groups)
		}
	}
	if len(file.Cases) < 20 || folded < 8 {
		t.Errorf("%d cases, %d folded rows: the file lost coverage", len(file.Cases), folded)
	}
}

// decodeHistoryEntryStrictly decodes one vector entry as the apps decode
// GET /v1/history and checks it re-encodes unchanged, so the entries are
// exactly what the API sends.
func decodeHistoryEntryStrictly(t *testing.T, about string, raw json.RawMessage) HistoryEntry {
	t.Helper()
	var h HistoryEntry
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&h); err != nil {
		t.Fatalf("%s: %v", about, err)
	}
	again, err := json.Marshal(h)
	if err != nil {
		t.Fatal(err)
	}
	var want, got any
	if err := json.Unmarshal(raw, &want); err != nil {
		t.Fatal(err)
	}
	if err := json.Unmarshal(again, &got); err != nil {
		t.Fatal(err)
	}
	if !reflect.DeepEqual(want, got) {
		t.Errorf("%s: entry changed on a round trip\nvector: %s\nre-encoded: %s", about, raw, again)
	}
	return h
}
