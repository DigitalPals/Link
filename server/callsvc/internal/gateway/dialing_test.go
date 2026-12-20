package gateway

import (
	"os"
	"os/exec"
	"slices"
	"testing"

	client "github.com/DigitalPals/link/server/callsvc/contract"
	c "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
)

// A fresh process tests the same immutable startup selection as link-callsvc.
func TestGenericDialing(t *testing.T) {
	if os.Getenv("LINK_TEST_DIALING_CHILD") == "" {
		for _, profile := range []client.DialingProfile{client.NLGeneric, client.BEGeneric} {
			t.Run(string(profile), func(t *testing.T) {
				cmd := exec.Command(os.Args[0], "-test.run=^TestGenericDialing$")
				cmd.Env = append(os.Environ(), "LINK_TEST_DIALING_CHILD=1", "LINK_DIALING_PROFILE="+string(profile))
				if out, err := cmd.CombinedOutput(); err != nil {
					t.Fatalf("profile test: %v\n%s", err, out)
				}
			})
		}
		return
	}
	if string(client.ActiveDialingProfile()) != os.Getenv("LINK_DIALING_PROFILE") {
		t.Fatal("profile ignored")
	}
	r := newRig(t)
	r.voiced(&asterisk{})
	r.pair()
	r.admin("calls on")
	r.sip = true
	r.fresh(nil, c.ReadsCommand)
	r.SetTester(&fakeTester{})
	if slices.Contains(r.Status().Commands.Supported, client.GatewayCommandTestCall) {
		t.Fatal("generic profile advertises voicemail test")
	}
	r.command(client.GatewayCommandTestCall, client.ErrGatewayCommandUnsupported)

	canonical, formatted, other := "+31612345678", "06 1234 5678", "+32470123456"
	blocked := []string{"1233", "12 33", "112", "0909123456", "*21#"}
	if client.ActiveDialingProfile() == client.BEGeneric {
		canonical, formatted, other = other, "+32 470 12 34 56", canonical
		const national = "0470123456"
		remote := c.IncomingCaller(canonical)
		if remote.Presentation != client.PresentationAllowed || remote.Number != canonical ||
			c.IncomingCaller(national) != (client.RemoteParty{Presentation: client.PresentationUnavailable}) {
			t.Fatal("only the canonical caller may cross the Gateway header")
		}
		if key, ok := client.ContactKey(formatted); !ok || key != remote.Number || client.NormalizeInboundPeer(canonical) != key {
			t.Fatal("call, SMS and international contact disagree")
		}
		if key, ok := client.ContactKey("0470 12 34 56"); !ok || key != national || client.NormalizeInboundPeer(national) != national {
			t.Fatal("assigned a country to an ambiguous contact or saved peer")
		}
		blocked = append(blocked, national, "0470 12 34 56")
	}
	for _, to := range append(blocked, canonical, formatted, other) {
		want := to == canonical || to == formatted
		call, callErr := (client.PlaceCallRequest{To: to}).Validate()
		sms, _, smsErr := (client.SendSMSRequest{To: to, Body: "test"}).Validate()
		_, favErr := client.ValidateFavourites([]client.FavouriteEntry{{Number: to}})
		if (callErr == nil) != want || (smsErr == nil) != want || (favErr == nil) != want ||
			want && (call != canonical || sms != canonical) {
			t.Fatal("call, text or favourite did not follow profile")
		}
		command := c.SMSCommand{Binding: r.claim.Binding, ID: r.claim.Credential, To: c.EncodeSMSData(to), Body: c.EncodeSMSData("test")}
		if c.DialTarget(to) != (to == canonical) || command.Valid() != (to == canonical) {
			t.Fatal("Gateway accepted a non-canonical or disallowed destination, or rejected the canonical one")
		}
	}
}
