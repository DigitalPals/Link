package contract

import (
	"bytes"
	"encoding/json"
	"os"
	"reflect"
	"testing"
)

// favouritesVectorsFile holds the ValidateFavourites vectors. The Kotlin and
// Swift ports read the same file.
const favouritesVectorsFile = "testdata/favourites_rules.json"

type favouritesVectorError struct {
	Status int       `json:"status"`
	Code   ErrorCode `json:"code"`
	Field  string    `json:"field"`
}

type favouritesVector struct {
	About string                 `json:"about"`
	In    []string               `json:"in"`
	Want  []string               `json:"want"`
	Error *favouritesVectorError `json:"error"`
}

func loadFavouritesVectors(t *testing.T) []favouritesVector {
	t.Helper()
	b, err := os.ReadFile(favouritesVectorsFile)
	if err != nil {
		t.Fatal(err)
	}
	dec := json.NewDecoder(bytes.NewReader(b))
	dec.DisallowUnknownFields()
	var file struct {
		Description string             `json:"description"`
		Cases       []favouritesVector `json:"cases"`
	}
	if err := dec.Decode(&file); err != nil {
		t.Fatalf("%s: %v", favouritesVectorsFile, err)
	}
	if file.Description == "" {
		t.Errorf("%s: no description", favouritesVectorsFile)
	}
	return file.Cases
}

func favouriteEntries(numbers []string) []FavouriteEntry {
	out := make([]FavouriteEntry, len(numbers))
	for i, n := range numbers {
		out[i] = FavouriteEntry{Number: n}
	}
	return out
}

func TestFavouritesRules(t *testing.T) {
	vs := loadFavouritesVectors(t)
	codes := map[ErrorCode]bool{}
	fields := map[string]bool{}
	seen := map[string]bool{}
	for _, v := range vs {
		if v.About == "" || seen[v.About] {
			t.Errorf("vector %q: about missing or repeated", v.About)
		}
		seen[v.About] = true
		if v.In == nil || (v.Want == nil) == (v.Error == nil) {
			t.Errorf("%s: needs \"in\" and exactly one of \"want\" and \"error\"", v.About)
			continue
		}
		got, fe := ValidateFavourites(favouriteEntries(v.In))
		if v.Error != nil {
			codes[v.Error.Code] = true
			fields[v.Error.Field] = true
			if v.Error.Status != v.Error.Code.HTTPStatus() || v.Error.Status != 422 {
				t.Errorf("%s: status %d, but %s is %d", v.About, v.Error.Status, v.Error.Code, v.Error.Code.HTTPStatus())
			}
			if fe == nil || fe.Code != v.Error.Code || fe.Field != v.Error.Field {
				t.Errorf("%s: ValidateFavourites = %v, %v; want %s on %s", v.About, got, fe, v.Error.Code, v.Error.Field)
			}
			continue
		}
		if fe != nil || got == nil || !reflect.DeepEqual(got, favouriteEntries(v.Want)) {
			t.Errorf("%s: ValidateFavourites = %v, %v; want %v", v.About, got, fe, v.Want)
			continue
		}
		// A stored list is valid as it is and its own normal form, and every
		// number is its own contact key, so the apps match it to a contact.
		if again, fe := ValidateFavourites(got); fe != nil || !SameFavourites(again, got) {
			t.Errorf("%s: stored list not stable: %v, %v", v.About, again, fe)
		}
		for _, e := range got {
			if key, ok := ContactKey(e.Number); !ok || key != e.Number {
				t.Errorf("%s: ContactKey(%q) = %q, %v", v.About, e.Number, key, ok)
			}
		}
	}
	if len(vs) < 30 {
		t.Errorf("%d vectors: the file lost coverage", len(vs))
	}
	for _, c := range []ErrorCode{ErrInvalidField, ErrNumberInvalid, ErrNumberEmergency, ErrNumberPremium,
		ErrNumberInternational, ErrNumberNotAllowed} {
		if !codes[c] {
			t.Errorf("no vector for %s", c)
		}
	}
	for _, f := range []string{FavouritesField, FavouriteNumberField(0), FavouriteNumberField(1)} {
		if !fields[f] {
			t.Errorf("no vector for field %s", f)
		}
	}
}

// TestFavouritesFollowDialPolicy: a single favourite is accepted exactly
// when POST /v1/calls would accept the number, with the same result or
// refusal code.
func TestFavouritesFollowDialPolicy(t *testing.T) {
	for _, v := range loadOutboundVectors(t) {
		got, fe := ValidateFavourites([]FavouriteEntry{{Number: v.In}})
		if v.Error == "" {
			if fe != nil || len(got) != 1 || got[0].Number != v.Want {
				t.Errorf("ValidateFavourites(%q) = %v, %v; want %q", v.In, got, fe, v.Want)
			}
		} else if fe == nil || fe.Code != v.Error || fe.Field != FavouriteNumberField(0) {
			t.Errorf("ValidateFavourites(%q) = %v, %v; want %s", v.In, got, fe, v.Error)
		}
	}
}

func TestPutFavouritesRequestValidate(t *testing.T) {
	if _, fe := (PutFavouritesRequest{Version: 3}).Validate(); fe == nil || fe.Code != ErrInvalidField || fe.Field != "favourites" {
		t.Errorf("missing list: %v, want invalid_field on favourites", fe)
	}
	got, fe := PutFavouritesRequest{Favourites: []FavouriteEntry{}}.Validate()
	if fe != nil || got == nil || len(got) != 0 {
		t.Errorf("empty list: %v, %v; want an empty, non-nil list", got, fe)
	}
	if b, _ := json.Marshal(FavouritesResponse{Favourites: got}); string(b) != `{"favourites":[],"version":0}` {
		t.Errorf("empty response encodes as %s", b)
	}
	got, fe = PutFavouritesRequest{Favourites: favouriteEntries([]string{"020 123 4567", "1233"})}.Validate()
	if fe != nil || !SameFavourites(got, favouriteEntries([]string{"+31201234567", "1233"})) {
		t.Errorf("list: %v, %v", got, fe)
	}
	if FavouriteNumberField(12) != "favourites[12].number" {
		t.Errorf("FavouriteNumberField(12) = %q", FavouriteNumberField(12))
	}
	if !containsValue(AllErrorCodes, ErrFavouritesChanged) || ErrFavouritesChanged.HTTPStatus() != 409 {
		t.Errorf("favourites_changed must be a known 409 code")
	}
}

func TestSameFavourites(t *testing.T) {
	a := favouriteEntries([]string{"+31612345678", "1233"})
	for _, c := range []struct {
		b    []FavouriteEntry
		same bool
	}{
		{favouriteEntries([]string{"+31612345678", "1233"}), true},
		{favouriteEntries([]string{"1233", "+31612345678"}), false},
		{favouriteEntries([]string{"+31612345678"}), false},
		{nil, false},
	} {
		if got := SameFavourites(a, c.b); got != c.same {
			t.Errorf("SameFavourites(%v, %v) = %v", a, c.b, got)
		}
	}
	if !SameFavourites(nil, []FavouriteEntry{}) {
		t.Errorf("nil and empty are the same list")
	}
}

// TestFavouritesFixturesAgree: the fixtures tell one story. The phone saw
// version 7 (the response) and moves the landline to the top (the request);
// the change makes version 8, which the event announces.
func TestFavouritesFixturesAgree(t *testing.T) {
	var resp FavouritesResponse
	var req PutFavouritesRequest
	var ev FavouritesEvent
	for name, v := range map[string]any{"favourites_response.json": &resp, "favourites_put_request.json": &req,
		"favourites_event.json": &ev} {
		if err := json.Unmarshal(readFixture(t, name), v); err != nil {
			t.Fatalf("%s: %v", name, err)
		}
	}
	stored, fe := req.Validate()
	if fe != nil || req.Version != resp.Version || SameFavourites(stored, resp.Favourites) ||
		len(stored) != len(resp.Favourites) || ev.Version != resp.Version+1 {
		t.Errorf("request %+v (%v), response %+v and event %+v do not follow each other", req, fe, resp, ev)
	}
	var e ErrorResponse
	if err := json.Unmarshal(readFixture(t, "error_favourites_changed.json"), &e); err != nil ||
		e.Error.Code != ErrFavouritesChanged || e.Error.Field != "" {
		t.Errorf("error_favourites_changed.json: %+v, %v", e, err)
	}
}
