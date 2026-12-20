package engine

import (
	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

// Favourites returns the shared favourites list and its version. Every
// enabled device sees the same list (AuthenticateDevice has already refused
// revoked and disabled devices).
func (e *Engine) Favourites() contract.FavouritesResponse {
	e.mu.RLock()
	defer e.mu.RUnlock()
	return e.state.Favourites.Response()
}

// PutFavourites replaces the shared favourites list for deviceID (see
// contract/favourites.go for the rules):
//
//   - a version other than the stored one is favourites_changed (409) and
//     changes nothing;
//   - then the list is validated (422 with a field);
//   - an identical list returns the stored list and version, with no write
//     and no event;
//   - a changed list is stored with the version + 1 and every enabled
//     device's open streams get the favourites event.
//
// Logs carry counts and versions, never a number.
func (e *Engine) PutFavourites(deviceID contract.DeviceID, req contract.PutFavouritesRequest) (contract.FavouritesResponse, *APIError) {
	e.mu.Lock()
	defer e.mu.Unlock()

	fav := &e.state.Favourites
	if req.Version != fav.Version {
		e.log.Info("favourites change refused: stale version", "device_id", deviceID,
			"version", req.Version, "stored_version", fav.Version)
		return contract.FavouritesResponse{}, apiErr(contract.ErrFavouritesChanged,
			"the favourites changed on another device: reload them and make the change again")
	}
	entries, fe := req.Validate()
	if fe != nil {
		e.log.Info("favourites change refused", "device_id", deviceID, "code", fe.Code, "field", fe.Field,
			"count", len(req.Favourites))
		return contract.FavouritesResponse{}, fieldAPIErr(fe.Code, fe.Field, favouritesRefusalMessage(fe))
	}

	prev := *fav
	if !fav.Replace(entries) {
		return fav.Response(), nil
	}
	if err := e.persistLocked("PutFavourites", store.DomainState); err != nil {
		*fav = prev
		return contract.FavouritesResponse{}, apiErr(contract.ErrInternal, "failed to persist favourites")
	}
	resp := fav.Response()
	e.log.Info("favourites changed", "device_id", deviceID, "count", len(resp.Favourites), "version", resp.Version)

	// Published under e.mu (Publish never blocks), so every stream sees the
	// versions in order.
	ev := contract.FavouritesEvent{Version: resp.Version}
	for _, d := range e.enabledDevicesLocked() {
		e.sse.Publish(d.ID, contract.EventFavourites, ev)
	}
	return resp, nil
}

func favouritesRefusalMessage(fe *contract.FieldError) string {
	switch {
	case fe.Code != contract.ErrInvalidField:
		return numberRefusalMessage(fe.Code)
	case fe.Field == contract.FavouritesField:
		return "favourites must be a list of at most 24 numbers"
	}
	return "this number is already a favourite"
}
