package contract

import "strconv"

// ---------------------------------------------------------------------------
// Favourites (GET/PUT /v1/favourites)
//
// Favourites are one ordered list of numbers on the server, shared by every
// enabled device: one person, two phones. They are numbers only; names,
// labels and contact ids never reach the server (each phone shows its own
// contact's name for a number).
//
// GET returns the list and its version. PUT replaces the whole list and
// carries the version the phone last saw:
//
//   - a version that differs from the stored one is 409 favourites_changed and
//     changes nothing: the phone reloads with GET, re-applies its one change
//     (add, remove or move) and sends again;
//   - otherwise the list is checked with PutFavouritesRequest.Validate (422
//     with a field on failure) and stored in its normalised form;
//   - the version becomes the stored version + 1 only when the normalised list
//     differs from the stored one; an identical PUT returns 200 with the same
//     version and sends no event;
//   - after a change every open event stream (every device, the sender's
//     too) gets EventFavourites with FavouritesEvent{Version}.
//
// The version starts at 0 with an empty list. The list lives in the state
// file until it is changed; revoking devices does not touch it.

// MaxFavourites is the most entries the list may hold.
const MaxFavourites = 24

// FavouriteEntry is one favourite: a number in the canonical form
// NormalizeOutbound gives (E.164, or "1233" for Odido voicemail).
type FavouriteEntry struct {
	Number string `json:"number"`
}

// FavouritesResponse is GET /v1/favourites and the 200 answer to PUT.
// Favourites is in the order the phones show it and never null.
type FavouritesResponse struct {
	Favourites []FavouriteEntry `json:"favourites"`
	Version    int64            `json:"version"`
}

// PutFavouritesRequest is PUT /v1/favourites: the whole ordered list, and the
// version the phone last saw (from GET, a PUT answer or a favourites event).
type PutFavouritesRequest struct {
	Favourites []FavouriteEntry `json:"favourites"`
	Version    int64            `json:"version"`
}

// FavouritesEvent is the data of the favourites event, sent to every open
// event stream after the list changed. The phone reloads with GET when
// Version is not the one it holds.
type FavouritesEvent struct {
	Version int64 `json:"version"`
}

// FavouritesField is the field of a 422 about the list as a whole (too many
// entries, or a missing list in a PUT).
const FavouritesField = "favourites"

// FavouriteNumberField is the field of a 422 about entry i:
// "favourites[i].number".
func FavouriteNumberField(i int) string {
	return "favourites[" + strconv.Itoa(i) + "].number"
}

// ValidateFavourites checks an ordered favourites list and returns it with
// every number normalised (never nil; an empty list is valid and clears the
// favourites). The checks, in this order:
//
//  1. more than MaxFavourites entries: invalid_field, field "favourites";
//  2. for each entry i in order:
//     a. NormalizeOutbound refuses the number: the same number_* code
//     POST /v1/calls returns, field "favourites[i].number";
//     b. the normalised number equals an earlier entry's: invalid_field,
//     field "favourites[i].number".
//
// Every code is a 422. The vectors in testdata/favourites_rules.json fix the
// behaviour for the Kotlin and Swift ports.
func ValidateFavourites(entries []FavouriteEntry) ([]FavouriteEntry, *FieldError) {
	if len(entries) > MaxFavourites {
		return nil, fieldErr(ErrInvalidField, FavouritesField)
	}
	out := make([]FavouriteEntry, 0, len(entries))
	seen := make(map[string]bool, len(entries))
	for i, e := range entries {
		n, refusal := NormalizeOutbound(e.Number)
		if refusal != "" {
			return nil, fieldErr(refusal, FavouriteNumberField(i))
		}
		if seen[n] {
			return nil, fieldErr(ErrInvalidField, FavouriteNumberField(i))
		}
		seen[n] = true
		out = append(out, FavouriteEntry{Number: n})
	}
	return out, nil
}

// Validate checks a PUT /v1/favourites body (after the version check) and
// returns the normalised list. A missing or null "favourites" is
// invalid_field, field "favourites", so a request that lost its list never
// clears the favourites; an empty array does.
func (r PutFavouritesRequest) Validate() ([]FavouriteEntry, *FieldError) {
	if r.Favourites == nil {
		return nil, fieldErr(ErrInvalidField, FavouritesField)
	}
	return ValidateFavourites(r.Favourites)
}

// SameFavourites reports whether two normalised lists hold the same numbers
// in the same order.
func SameFavourites(a, b []FavouriteEntry) bool {
	if len(a) != len(b) {
		return false
	}
	for i := range a {
		if a[i] != b[i] {
			return false
		}
	}
	return true
}
