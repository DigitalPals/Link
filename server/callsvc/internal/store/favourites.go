package store

import "github.com/DigitalPals/link/server/callsvc/contract"

// FavouritesRecord is the shared favourites list behind GET/PUT
// /v1/favourites: numbers as contract.ValidateFavourites gives them, in
// display order, and the version that counts the changes. The zero value
// (what a state file from before favourites loads as) is an empty list at
// version 0.
type FavouritesRecord struct {
	Numbers []string `json:"numbers"`
	Version int64    `json:"version"`
}

// Response builds the API answer; Favourites is never nil.
func (f *FavouritesRecord) Response() contract.FavouritesResponse {
	out := make([]contract.FavouriteEntry, len(f.Numbers))
	for i, n := range f.Numbers {
		out[i] = contract.FavouriteEntry{Number: n}
	}
	return contract.FavouritesResponse{Favourites: out, Version: f.Version}
}

// Replace stores entries (already validated and normalised) as the list.
// It reports whether the list changed; only then does the version go up by
// one.
func (f *FavouritesRecord) Replace(entries []contract.FavouriteEntry) bool {
	if contract.SameFavourites(f.Response().Favourites, entries) {
		return false
	}
	numbers := make([]string, len(entries))
	for i, e := range entries {
		numbers[i] = e.Number
	}
	f.Numbers = numbers
	f.Version++
	return true
}
