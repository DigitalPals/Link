package engine

import (
	"sort"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

// Status is GET /v1/status without its Gateway part, which the device API
// takes from the Gateway listener: the server, the line and every enabled
// phone, for the device that asks. Fixed states and numbers only, no IDs.
func (e *Engine) Status(deviceID contract.DeviceID) contract.StatusResponse {
	e.mu.RLock()
	defer e.mu.RUnlock()

	active := 0
	for _, c := range e.state.Calls {
		if c.State.Active() {
			active++
		}
	}
	route := contract.LineRouteGateway
	registration := contract.LineRegistrationUnknown
	if e.cfg.TrunkProbe != nil && e.trunkChecked && !e.trunkProbeFailing {
		registration = contract.LineUnregistered
		if e.trunkRegistered {
			registration = contract.LineRegistered
		}
	}
	devices := make([]*store.Device, 0, len(e.state.Devices))
	for _, d := range e.state.Devices {
		if !d.Revoked && d.Enabled {
			devices = append(devices, d)
		}
	}
	sort.Slice(devices, func(i, j int) bool {
		if devices[i].CreatedAt.Equal(devices[j].CreatedAt) {
			return devices[i].ID < devices[j].ID
		}
		return devices[i].CreatedAt.Before(devices[j].CreatedAt)
	})
	phones := make([]contract.PhoneHealth, 0, len(devices))
	for _, d := range devices {
		phones = append(phones, contract.PhoneHealth{
			Name: d.Name, Platform: d.Platform, AppVersion: d.AppVersion,
			PushReady: e.pushReadyLocked(d), ThisDevice: d.ID == deviceID, LastSeenAt: d.LastSeen(),
		})
	}
	return contract.StatusResponse{
		Server: contract.ServerHealth{
			Version: e.cfg.Version, StartedAt: e.startedAt, ARIConnected: e.ariConnected,
			StorageWritable: e.store == nil || e.store.Writable(), ActiveCalls: active,
		},
		Line: contract.LineHealth{
			Route: route, Registration: registration, SMS: e.smsStatus, Issues: e.lineIssuesDownLocked(),
		},
		Phones: phones,
	}
}

// pushReadyLocked reports whether Link can ring d: a registered call push
// token and a configured sender for its provider (AdminHealth's count).
func (e *Engine) pushReadyLocked(d *store.Device) bool {
	return d.Push.Registered && d.Push.Token != "" && d.Push.Provider.Supports(contract.PushCallIncoming) &&
		e.push.Configured(d.Push.Provider)
}
