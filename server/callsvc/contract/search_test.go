package contract

import (
	"bytes"
	"encoding/json"
	"os"
	"testing"
	"unicode"
)

// contactSearchFile holds the SearchName and SearchNumber vectors. The Kotlin
// and Swift ports read the same file.
const contactSearchFile = "testdata/contact_search.json"

type nameSearchVector struct {
	Query string `json:"query"`
	Name  string `json:"name"`
	Match bool   `json:"match"`
}

type numberSearchVector struct {
	Query  string `json:"query"`
	Number string `json:"number"`
	Match  bool   `json:"match"`
}

func loadContactSearch(t *testing.T) ([]nameSearchVector, []numberSearchVector) {
	t.Helper()
	b, err := os.ReadFile(contactSearchFile)
	if err != nil {
		t.Fatal(err)
	}
	dec := json.NewDecoder(bytes.NewReader(b))
	dec.DisallowUnknownFields()
	var file struct {
		Description string               `json:"description"`
		Name        []nameSearchVector   `json:"name"`
		Number      []numberSearchVector `json:"number"`
	}
	if err := dec.Decode(&file); err != nil {
		t.Fatalf("%s: %v", contactSearchFile, err)
	}
	if file.Description == "" {
		t.Errorf("%s: no description", contactSearchFile)
	}
	return file.Name, file.Number
}

func TestSearchName(t *testing.T) {
	vs, _ := loadContactSearch(t)
	seen := map[nameSearchVector]bool{}
	matches := 0
	for _, v := range vs {
		key := nameSearchVector{Query: v.Query, Name: v.Name}
		if seen[key] {
			t.Errorf("duplicate vector %q / %q", v.Query, v.Name)
		}
		seen[key] = true
		if v.Match {
			matches++
		}
		if got := SearchName(v.Query, v.Name); got != v.Match {
			t.Errorf("SearchName(%q, %q) = %v, want %v", v.Query, v.Name, got, v.Match)
		}
		// The vectors use only letters the table folds the way the
		// platforms' own normalisation does, so the ports can rely on it.
		for _, s := range []string{v.Query, v.Name} {
			for _, r := range s {
				if r >= 0x80 && !(r >= 0xc0 && r <= 0x17f && unicode.IsLetter(r)) && r != '’' && !(r >= 0xff10 && r <= 0xff19) {
					t.Errorf("vector %q / %q: %U is outside the shared table", v.Query, v.Name, r)
				}
			}
		}
	}
	if len(vs) < 40 || matches < 20 || len(vs)-matches < 15 {
		t.Errorf("%d name vectors, %d matching: the file lost coverage", len(vs), matches)
	}
	// Go only: decomposed input (NFD) folds like composed input.
	if !SearchName("amel", "Amélie") || !SearchName("amé", "Amélie") {
		t.Errorf("combining marks are not dropped")
	}
}

func TestSearchNumber(t *testing.T) {
	_, vs := loadContactSearch(t)
	seen := map[numberSearchVector]bool{}
	matches := 0
	for _, v := range vs {
		key := numberSearchVector{Query: v.Query, Number: v.Number}
		if seen[key] {
			t.Errorf("duplicate vector %q / %q", v.Query, v.Number)
		}
		seen[key] = true
		if v.Match {
			matches++
		}
		if got := SearchNumber(v.Query, v.Number); got != v.Match {
			t.Errorf("SearchNumber(%q, %q) = %v, want %v", v.Query, v.Number, got, v.Match)
		}
		// Every number in the file is a contact key, as the apps pass them.
		if v.Number != "" {
			if key, ok := ContactKey(v.Number); !ok || key != v.Number {
				t.Errorf("vector number %q is not a contact key", v.Number)
			}
		}
	}
	if len(vs) < 40 || matches < 20 || len(vs)-matches < 15 {
		t.Errorf("%d number vectors, %d matching: the file lost coverage", len(vs), matches)
	}
	for _, in := range []string{"0612", "612", "31612", "+31 6 12", "0031612", "06-12", "0712", "6"} {
		if !seen[numberSearchVector{Query: in, Number: "+31612345678"}] {
			t.Errorf("vector %q for +31612345678 missing", in)
		}
	}
}

// TestSearchFoldTable: every letter of Latin-1 Supplement and Latin
// Extended-A folds to ASCII letters, except the three without a base
// letter; the table's keys are folded forms and its values ASCII.
func TestSearchFoldTable(t *testing.T) {
	keep := map[rune]bool{'ĸ': true, 'ŉ': true, 'Ŋ': true, 'ŋ': true}
	for r := rune(0xc0); r <= 0x17f; r++ {
		if !unicode.IsLetter(r) {
			continue
		}
		folded := string(foldSearchText(string(r)))
		if keep[r] {
			if folded != string(unicode.ToLower(r)) {
				t.Errorf("%c folds to %q, want it kept", r, folded)
			}
			continue
		}
		if folded == "" {
			t.Errorf("%c folds to nothing", r)
		}
		for _, c := range folded {
			if c < 'a' || c > 'z' {
				t.Errorf("%c (%U) folds to %q, not ASCII letters", r, r, folded)
				break
			}
		}
	}
	for k, v := range searchFoldTable {
		if unicode.ToLower(unicode.ToUpper(k)) != k {
			t.Errorf("table key %c is not case folded", k)
		}
		for _, c := range v {
			if c < 'a' || c > 'z' {
				t.Errorf("table value %q for %c is not ASCII", v, k)
			}
		}
	}
}
