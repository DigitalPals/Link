package gateway

import (
	"testing"
	"time"

	client "github.com/DigitalPals/link/server/callsvc/contract"
	c "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
)

func TestDeviceWarningsNeedSustainedFreshEvidence(t *testing.T) {
	var alerts deviceAlerts
	observe := func(sec int, bad, known bool, want client.GatewayChange) {
		t.Helper()
		if got := alerts.observe(time.Duration(sec)*time.Second, bad, known); got != want {
			t.Fatalf("at %d: %q, want %q", sec, got, want)
		}
	}
	observe(0, true, true, "")
	observe(10, false, true, "")
	observe(20, true, true, "")
	observe(40, true, true, "")
	observe(60, true, false, "")
	observe(80, true, true, "")
	observe(100, true, true, "")
	observe(120, true, true, "")
	observe(140, true, true, client.GatewayChangeWarning)
	observe(150, true, true, "")
	observe(160, false, true, "")
	observe(220, false, true, "")
	observe(240, false, true, "")
	observe(260, false, true, "")
	observe(280, false, true, client.GatewayChangeRecovered)
	observe(290, false, true, "")
}

func TestDeviceAlertsUseNegotiatedCurrentReportsWithoutChangingRoutes(t *testing.T) {
	m := newMissedRig(t)
	m.sip = true
	p := newPixelHTTP(m.rig)
	if _, code := m.SetSwitches(client.GatewaySwitchesRequest{Management: &client.GatewayManagementPatch{
		Revision: m.Status().Management.Revision, Screen: ptr(true),
	}}); code != "" {
		t.Fatal(code)
	}
	got := c.ManagementReport{
		Revision: m.Status().Management.Revision, Silent: client.GatewayManagementOff, Screen: client.GatewayManagementChanged,
		Media: client.GatewayManagementOff, Consent: true, Root: true, Display: client.GatewayDisplayOff, Power: client.GatewayPowerOK,
	}
	check := func(times int, want client.GatewayChange) {
		t.Helper()
		for range times {
			ch, err := c.Decode[c.Challenge](p.poll(reads(c.ReadsManagement)))
			if err != nil || ch.Management == nil {
				t.Fatal("management was not negotiated")
			}
			report := ready(ch)
			report.Management = &got
			p.post(c.ReportPath, wire(report), 200)
			if !m.Routes().Calls {
				t.Fatal("a settings report interrupted calls")
			}
			m.ticks += 20 * time.Second
			m.clock = m.clock.Add(20 * time.Second)
		}
		if changes := m.take(); want == "" && len(changes) != 0 || want != "" && (len(changes) != 1 || changes[0] != want) {
			t.Fatalf("got %v, want %q", changes, want)
		}
	}
	got.Consent = false
	check(4, "")
	got.Consent = true
	check(4, client.GatewayChangeWarning)
	got.Screen = client.GatewayManagementPending
	check(4, "")
	got.Screen = client.GatewayManagementApplied
	current := got.Revision
	got.Revision = "0000000000000000"
	check(4, "")
	got.Revision = current
	check(4, client.GatewayChangeRecovered)
	got.Power = client.GatewayPowerHot
	check(5, client.GatewayChangeWarning)
	got.Power = client.GatewayPowerUnknown
	check(4, "")
	got.Power = client.GatewayPowerOK
	check(4, client.GatewayChangeRecovered)
}
