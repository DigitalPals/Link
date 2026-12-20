package store

import (
	"encoding/json"
	"os"
	"path/filepath"
	"testing"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

func favouriteList(numbers ...string) []contract.FavouriteEntry {
	out := make([]contract.FavouriteEntry, len(numbers))
	for i, n := range numbers {
		out[i] = contract.FavouriteEntry{Number: n}
	}
	return out
}

func TestFavouritesReplaceBumpsOnlyOnChange(t *testing.T) {
	var f FavouritesRecord
	if r := f.Response(); r.Favourites == nil || len(r.Favourites) != 0 || r.Version != 0 {
		t.Fatalf("zero record: %+v", r)
	}
	if f.Replace(favouriteList()) || f.Version != 0 {
		t.Fatalf("an empty list on an empty record is no change: version %d", f.Version)
	}
	steps := []struct {
		list    []contract.FavouriteEntry
		changed bool
		version int64
	}{
		{favouriteList("+31612345678", "+31201234567"), true, 1},
		{favouriteList("+31612345678", "+31201234567"), false, 1},
		{favouriteList("+31201234567", "+31612345678"), true, 2},
		{favouriteList("+31201234567", "+31612345678", "1233"), true, 3},
		{favouriteList("+31201234567", "+31612345678"), true, 4},
		{favouriteList(), true, 5},
		{favouriteList(), false, 5},
	}
	for i, s := range steps {
		if got := f.Replace(s.list); got != s.changed || f.Version != s.version {
			t.Fatalf("step %d: changed %v version %d, want %v %d", i, got, f.Version, s.changed, s.version)
		}
		if r := f.Response(); !contract.SameFavourites(r.Favourites, s.list) || r.Version != s.version {
			t.Fatalf("step %d: response %+v", i, r)
		}
	}
	// The record keeps its own copy.
	list := favouriteList("+31612345678")
	f.Replace(list)
	list[0].Number = "+31687654321"
	if f.Numbers[0] != "+31612345678" {
		t.Fatal("Replace kept the caller's slice")
	}
}

func TestFavouritesPersistAndOldStateFile(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "state")
	fs, st, err := Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	if st.Favourites.Numbers == nil || len(st.Favourites.Numbers) != 0 || st.Favourites.Version != 0 {
		t.Fatalf("new state: %+v", st.Favourites)
	}
	st.Favourites.Replace(favouriteList("+31612345678", "1233"))
	if err := fs.Save(st); err != nil {
		t.Fatal(err)
	}
	_, st2, err := Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	if r := st2.Favourites.Response(); !contract.SameFavourites(r.Favourites, favouriteList("+31612345678", "1233")) || r.Version != 1 {
		t.Fatalf("after reopen: %+v", r)
	}

	// A state file written before favourites existed has no "favourites"
	// key: it loads as an empty list at version 0.
	path := filepath.Join(dir, "state.json")
	raw, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	var doc map[string]json.RawMessage
	if err := json.Unmarshal(raw, &doc); err != nil {
		t.Fatal(err)
	}
	if string(doc["favourites"]) == "" {
		t.Fatal("state file has no favourites key")
	}
	delete(doc, "favourites")
	old, _ := json.Marshal(doc)
	if err := os.WriteFile(path, old, 0o600); err != nil {
		t.Fatal(err)
	}
	fs3, st3, err := Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	if st3.Favourites.Numbers == nil || len(st3.Favourites.Numbers) != 0 || st3.Favourites.Version != 0 {
		t.Fatalf("old state file: %+v", st3.Favourites)
	}
	if b, _ := json.Marshal(st3.Favourites.Response()); string(b) != `{"favourites":[],"version":0}` {
		t.Fatalf("old state file response: %s", b)
	}
	if err := fs3.Save(st3); err != nil {
		t.Fatal(err)
	}
}
