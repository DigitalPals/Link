package gateway

import (
	"bufio"
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/json"
	"fmt"
	"io"
	"log"
	"math/big"
	"net"
	"net/http/httptest"
	"net/netip"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	client "github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/apprelease"
	c "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
)

const host = "192.168.10.2"

func certificate(t *testing.T) tls.Certificate {
	t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	leaf := &x509.Certificate{
		SerialNumber: big.NewInt(1), Subject: pkix.Name{CommonName: "Link Gateway"},
		NotBefore: time.Now().Add(-time.Hour), NotAfter: time.Now().Add(time.Hour),
		IPAddresses: []net.IP{net.ParseIP(host)},
	}
	der, err := x509.CreateCertificate(rand.Reader, leaf, leaf, &key.PublicKey, key)
	if err != nil {
		t.Fatal(err)
	}
	return tls.Certificate{Certificate: [][]byte{der}, PrivateKey: key}
}

func directory(t *testing.T) *os.File {
	t.Helper()
	path := t.TempDir()
	if os.Chmod(path, 0700) != nil {
		t.Fatal("private directory")
	}
	dir, err := os.Open(path)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { dir.Close() })
	return dir
}

type rig struct {
	*testing.T
	*Slot
	dir   *os.File
	cert  tls.Certificate
	claim c.Claim
	clock time.Time
	ticks time.Duration
	sip   bool
	// voiceOnly starts Link without the Gateway as its SMS provider.
	voiceOnly bool
}

func newRig(t *testing.T) *rig {
	r := &rig{T: t, dir: directory(t), cert: certificate(t), claim: c.Claim{Credential: randomToken(), Binding: randomToken()}, clock: time.Now()}
	r.restart()
	return r
}

func (r *rig) restart() {
	var err error
	r.Slot, err = open(r.dir, host, 8443, r.cert, func() bool { return r.sip })
	if err != nil {
		r.Fatal(err)
	}
	r.now = func() time.Time { return r.clock }
	r.elapsed = func() time.Duration { return r.ticks }
	if !r.voiceOnly {
		r.SelectSMS()
	}
	if r.Routes() != (c.Routes{}) {
		r.Fatal("restored live routes")
	}
}
func (r *rig) admin(command string) string {
	r.Helper()
	out, err := r.Admin(command)
	if err != nil {
		r.Fatal(err)
	}
	return out
}

func wire[T c.Message](msg T) []byte {
	b, err := c.Encode(msg)
	if err != nil {
		panic(err)
	}
	return b
}

func (r *rig) request(path string, token c.Token, raw []byte, want int) []byte {
	r.Helper()
	status, body := r.exchange(path, token, raw, true)
	if status != want || status != 200 && len(body) != 0 {
		r.Fatalf("status %d want %d", status, want)
	}
	return body
}

func (r *rig) poll(want int) c.Challenge {
	r.Helper()
	body := r.request(c.PollPath, r.claim.Credential, wire(c.Poll{Binding: r.claim.Binding}), want)
	challenge, err := c.Decode[c.Challenge](body)
	if want == 200 && err != nil {
		r.Fatal(err)
	}
	return challenge
}

// invite asks for a code as the owner does through the device API.
func (r *rig) invite() c.Invitation {
	r.Helper()
	out, code := r.Invite()
	i, err := c.Decode[c.Invitation]([]byte(out.Invitation))
	if code != "" || err != nil || i.Expires != r.clock.Unix()+300 || !out.ExpiresAt.Equal(time.Unix(i.Expires, 0)) ||
		i.Host != host || i.Pin != r.target.Pin || r.Status().State != client.GatewayInvited {
		r.Fatal("invitation")
	}
	return i
}

// claimed claims a new code as the Pixel does. The claim waits for the
// owner: Link shows its code and name, and the Pixel polls with 202.
func (r *rig) claimed() client.GatewayClaim {
	r.Helper()
	i := r.invite()
	r.request(c.ClaimPath, i.Invite, wire(r.claim), 202)
	r.request(c.ClaimPath, i.Invite, wire(r.claim), 401)
	r.poll(202)
	st := r.Status()
	if st.State != client.GatewayClaimed || st.Claim == nil || st.Claim.Code != string(r.claim.Confirmation(i.Pin)) ||
		st.Claim.Name != r.claim.Name || !st.InvitationExpiresAt.Equal(time.Unix(i.Expires, 0)) || st.Validate() != nil {
		r.Fatalf("claim state %+v", st)
	}
	return *st.Claim
}

// pair claims a new code and confirms it as the owner does in the Link app.
func (r *rig) pair() {
	r.Helper()
	claim := r.claimed()
	if st, code := r.Confirm(client.GatewayConfirmation{Code: claim.Code}); code != "" || st.State != client.GatewayPaired ||
		st.Switches != (client.GatewaySwitches{}) || st.Claim != nil || st.Validate() != nil {
		r.Fatalf("pairing state %+v %q", st, code)
	}
	if _, code := r.Invite(); code != client.ErrGatewayPaired {
		r.Fatal("replaced pairing")
	}
	if r.poll(200).Enabled != (c.Routes{}) {
		r.Fatal("automatic enablement")
	}
}

func ready(ch c.Challenge) c.Report {
	return c.Report{Nonce: ch.Nonce, Selection: c.Matched, Network: c.Ready, IncomingSIP: c.Ready, Audio: c.Ready, SMS: c.Ready}
}
func (r *rig) report(report c.Report, want c.Routes) {
	r.Helper()
	body := r.request(c.ReportPath, r.claim.Credential, wire(report), 200)
	if !bytes.Equal(body, wire(want)) || r.Routes() != want {
		r.Fatal("route mismatch")
	}
}

func TestSingleClaim(t *testing.T) {
	r := newRig(t)
	r.poll(401)
	i := r.invite()
	r.request(c.ClaimPath, randomToken(), wire(r.claim), 401)
	r.poll(401)
	var wg sync.WaitGroup
	statuses := make(chan int, 16)
	claims := make(chan c.Claim, cap(statuses))
	for range cap(statuses) {
		wg.Add(1)
		go func() {
			defer wg.Done()
			// Overlapping scans, each with its own keys, and owner reads.
			claim := c.Claim{Credential: randomToken(), Binding: randomToken()}
			status, _ := r.exchange(c.ClaimPath, i.Invite, wire(claim), true)
			r.Status()
			if status == 202 {
				claims <- claim
			}
			statuses <- status
		}()
	}
	wg.Wait()
	close(statuses)
	close(claims)
	hits := 0
	for n := range statuses {
		if n == 202 {
			hits++
		} else if n != 401 {
			t.Fatal(n)
		}
	}
	if hits != 1 || r.Slot.invite != [32]byte{} || r.Slot.setup.Phase() != c.Pending || r.Status().State != client.GatewayClaimed {
		t.Fatal("invitation reuse")
	}
	r.claim = <-claims
	r.poll(202)
	if r.Slot.pair != (record{}) {
		t.Fatal("saved before the owner confirmed")
	}
	// Overlapping taps (two phones, or a retry): exactly one pairs.
	code := r.Status().Claim.Code
	results := make(chan client.ErrorCode, 8)
	for range cap(results) {
		wg.Add(1)
		go func() {
			defer wg.Done()
			_, e := r.Confirm(client.GatewayConfirmation{Code: code})
			results <- e
		}()
	}
	wg.Wait()
	close(results)
	paired := 0
	for e := range results {
		if e == "" {
			paired++
		} else if e != client.ErrGatewayNotClaimed {
			t.Fatal(e)
		}
	}
	if paired != 1 || r.Slot.setup.Phase() != c.Empty || r.Status().State != client.GatewayPaired {
		t.Fatal("confirmation reuse")
	}
	r.poll(200)
	if r.Slot.pair.Account == "" {
		t.Fatal("no SIP account at confirmation")
	}
	r.admin("sms on")
	r.restart()
	if r.poll(200).Enabled != (c.Routes{SMS: true}) || r.Status().State != client.GatewayPaired {
		t.Fatal("confirmed pairing lost on restart")
	}
	r.request(c.ClaimPath, i.Invite, wire(r.claim), 401)
}

// A confirmation whose pairing cannot be saved durably is never
// acknowledged, and the spent code stays spent.
func TestClaimCommitFailure(t *testing.T) {
	r := newRig(t)
	claim := r.claimed()
	r.save = func(record) error { return io.ErrShortWrite }
	if st, code := r.Confirm(client.GatewayConfirmation{Code: claim.Code}); code != client.ErrGatewayUnavailable || st.State != client.GatewayUnavailable {
		t.Fatal("failed confirmation reported a pairing")
	}
	r.poll(503)
	if st := r.Status(); st.State != client.GatewayUnavailable || st.Pixel != nil {
		t.Fatal("failed claim reported a pairing")
	}
	if _, code := r.Invite(); code != client.ErrGatewayUnavailable {
		t.Fatal("new code while storage is uncertain")
	}
	r.restart()
	r.poll(401)
	if r.Status().State != client.GatewayEmpty {
		t.Fatal("state after restart")
	}
}

// The owner confirms only the claim waiting now, with its own code, before
// the deadline. Anything else leaves the claim (or nothing) as it was.
func TestConfirmation(t *testing.T) {
	r := newRig(t)
	if _, code := r.Confirm(client.GatewayConfirmation{Code: "0123456789abcdef"}); code != client.ErrGatewayNotClaimed {
		t.Fatal("confirmed nothing")
	}
	r.invite()
	if _, code := r.Confirm(client.GatewayConfirmation{Code: "0123456789abcdef"}); code != client.ErrGatewayNotClaimed || r.Status().State != client.GatewayInvited {
		t.Fatal("confirmed an unclaimed invitation")
	}
	r.claim.Name = "Pixel 9 Pro XL"
	first := r.claimed()
	// A wrong code (another claim's, or a typo) neither pairs nor cancels.
	if _, code := r.Confirm(client.GatewayConfirmation{Code: "0123456789abcdef"}); code != client.ErrGatewayNotClaimed || r.Status().State != client.GatewayClaimed {
		t.Fatal("wrong code")
	}
	// Only the claimant learns it is waiting; nothing else is served.
	other := c.Claim{Credential: randomToken(), Binding: randomToken()}
	r.request(c.PollPath, other.Credential, wire(c.Poll{Binding: r.claim.Binding}), 401)
	r.request(c.PollPath, r.claim.Credential, wire(c.Poll{Binding: other.Binding}), 401)
	r.request(c.ReportPath, r.claim.Credential, wire(ready(c.Challenge{Nonce: randomToken()})), 401)
	r.request(c.VoicePath, r.claim.Credential, wire(c.Poll{Binding: r.claim.Binding}), 401)
	r.request(c.SMSNextPath, r.claim.Credential, wire(c.Poll{Binding: r.claim.Binding}), 401)
	r.request(c.PollPath, r.claim.Credential, []byte("{}"), 400)
	r.poll(202)
	// A new invitation replaces the claim: its code no longer pairs, and
	// the replaced claimant is refused.
	r.invite()
	if _, code := r.Confirm(client.GatewayConfirmation{Code: first.Code}); code != client.ErrGatewayNotClaimed {
		t.Fatal("replaced claim confirmed")
	}
	r.poll(401)
	// Removal cancels a claim; a restart forgets it.
	r.claim = c.Claim{Credential: randomToken(), Binding: randomToken()}
	second := r.claimed()
	if st, code := r.Remove(); code != "" || st.State != client.GatewayEmpty {
		t.Fatal("cancel claim")
	}
	if _, code := r.Confirm(client.GatewayConfirmation{Code: second.Code}); code != client.ErrGatewayNotClaimed {
		t.Fatal("cancelled claim confirmed")
	}
	r.claim = c.Claim{Credential: randomToken(), Binding: randomToken()}
	third := r.claimed()
	r.restart()
	if _, code := r.Confirm(client.GatewayConfirmation{Code: third.Code}); code != client.ErrGatewayNotClaimed || r.Status().State != client.GatewayEmpty {
		t.Fatal("claim survived a restart")
	}
	r.poll(401)
	// The ordinary case: the claim the owner sees is the one that pairs.
	r.claim = c.Claim{Credential: randomToken(), Binding: randomToken(), Name: "Pixel 9 Pro XL"}
	r.pair()
	if r.Status().State != client.GatewayPaired {
		t.Fatal("pair")
	}
}

func TestDeadlineAndRollback(t *testing.T) {
	r := newRig(t)
	for _, change := range []func(){
		func() { r.clock = r.clock.Add(c.InviteTTL) },
		func() { r.clock = r.clock.Add(-time.Second) }, // behind the last reading
		func() { r.ticks += c.InviteTTL },
		func() { r.ticks -= 11 * time.Second }, // before the code was made
	} {
		i := r.invite()
		r.clock = r.clock.Add(10 * time.Second)
		r.ticks += 10 * time.Second
		if r.Status().State != client.GatewayInvited {
			t.Fatal("code expired early")
		}
		change()
		if st := r.Status(); st.State != client.GatewayEmpty || st.InvitationExpiresAt != nil || r.Slot.invite != [32]byte{} {
			t.Fatal("expired code kept")
		}
		r.request(c.ClaimPath, i.Invite, wire(r.claim), 401)
		r.poll(401)
	}
	// A claim lapses at the same deadline, by either clock.
	for _, change := range []func(){
		func() { r.clock = r.clock.Add(c.InviteTTL) },
		func() { r.clock = r.clock.Add(-time.Second) },
		func() { r.ticks += c.InviteTTL },
		func() { r.ticks -= 11 * time.Second },
	} {
		claim := r.claimed()
		r.clock = r.clock.Add(10 * time.Second)
		r.ticks += 10 * time.Second
		r.poll(202)
		change()
		if st := r.Status(); st.State != client.GatewayEmpty || st.Claim != nil || r.Slot.claimed != (record{}) || r.Slot.code != "" {
			t.Fatal("expired claim kept")
		}
		if _, code := r.Confirm(client.GatewayConfirmation{Code: claim.Code}); code != client.ErrGatewayNotClaimed {
			t.Fatal("expired claim confirmed")
		}
		r.poll(401)
	}
	// A code never survives a restart.
	i := r.invite()
	r.restart()
	r.request(c.ClaimPath, i.Invite, wire(r.claim), 401)
	if r.Status().State != client.GatewayEmpty {
		t.Fatal("restored invitation")
	}
}

func TestPairRestartRevokeAndChange(t *testing.T) {
	r := newRig(t)
	r.pair()
	r.request(c.PollPath, r.claim.Credential, wire(c.Poll{Binding: randomToken()}), 401)
	r.admin("calls on")
	r.report(ready(r.poll(200)), c.Routes{})
	r.sip = true
	if r.Routes().Calls {
		t.Fatal("restored contact reused a denied exchange")
	}
	r.report(ready(r.poll(200)), c.Routes{Calls: true})
	r.sip = false
	if r.Routes().Calls {
		t.Fatal("accepted missing contact")
	}
	r.admin("sms on")
	if r.Routes() != (c.Routes{}) {
		t.Fatal("changed switches reused evidence")
	}
	r.report(ready(r.poll(200)), c.Routes{SMS: true})
	r.restart()
	if r.poll(200).Enabled != (c.Routes{Calls: true, SMS: true}) {
		t.Fatal("lost switch")
	}
	r.admin("calls off")
	r.sip = true
	r.report(ready(r.poll(200)), c.Routes{SMS: true})
	for _, selection := range []c.Selection{c.Missing, c.Unverified, c.Changed} {
		report := ready(r.poll(200))
		report.Selection = selection
		if selection == c.Changed {
			r.request(c.ReportPath, r.claim.Credential, wire(report), 401)
		} else {
			r.report(report, c.Routes{})
		}
	}
	r.restart()
	r.poll(401)
	r.pair()
	r.admin("revoke")
	r.poll(401)
	r.restart()
	r.poll(401)
}

func TestEvidenceExpiresAndCannotBeReused(t *testing.T) {
	r := newRig(t)
	r.pair()
	r.admin("sms on")
	report := ready(r.poll(200))
	r.ticks += 29 * time.Second
	r.report(report, c.Routes{SMS: true})
	r.ticks += time.Second
	if r.Routes().SMS || !strings.Contains(r.admin("status"), "SMS unknown") {
		t.Fatal("late report extended lifetime")
	}
	report = ready(r.poll(200))
	r.report(report, c.Routes{SMS: true})
	r.request(c.ReportPath, r.claim.Credential, wire(report), 409)
	if r.Routes().SMS {
		t.Fatal("replay retained access")
	}
	report = ready(r.poll(200))
	r.poll(200)
	r.request(c.ReportPath, r.claim.Credential, wire(report), 409)
	report = ready(r.poll(200))
	r.admin("calls on")
	r.request(c.ReportPath, r.claim.Credential, wire(report), 409)
	report = ready(r.poll(200))
	r.ticks += 30 * time.Second
	r.request(c.ReportPath, r.claim.Credential, wire(report), 409)
	report = ready(r.poll(200))
	r.ticks--
	r.request(c.ReportPath, r.claim.Credential, wire(report), 409)
	r.report(ready(r.poll(200)), c.Routes{SMS: true})
	r.request(c.ReportPath, r.claim.Credential, []byte("{}"), 400)
	if r.Routes().SMS {
		t.Fatal("invalid report retained access")
	}
}

func TestOwnerStorageAndRedaction(t *testing.T) {
	r := newRig(t)
	r.claim.Name = "Pixel 9 Pro XL"
	i := r.invite()
	code := string(i.Invite)
	r.request(c.ClaimPath, i.Invite, wire(r.claim), 202)
	comparison := r.Status().Claim.Code
	if strings.Contains(r.admin("status")+fmt.Sprintf("%+v %v", r.Slot, r.Slot.code), comparison) {
		t.Fatal("comparison code in a log form")
	}
	if _, e := r.Confirm(client.GatewayConfirmation{Code: comparison}); e != "" {
		t.Fatal(e)
	}
	report := ready(r.poll(200))
	r.report(report, c.Routes{})
	path := filepath.Join(r.dir.Name(), "pairing.json")
	raw, err := os.ReadFile(path)
	if err != nil || !private(path, false) {
		t.Fatal("storage")
	}
	owner, _ := json.Marshal(r.Status())
	status := r.admin("status") + fmt.Sprintf("%+v %#v", r.Slot, r.Slot.pair) + string(owner)
	for _, secret := range []string{r.Slot.pair.Account, r.Slot.pair.Password} {
		if strings.Contains(status, secret) {
			t.Fatal("SIP account in status")
		}
	}
	for _, secret := range []string{string(r.claim.Credential), string(r.claim.Binding), code, string(report.Nonce), "incomingSip", comparison, r.claim.Name} {
		if strings.Contains(status+string(raw), secret) {
			t.Fatal("private or live data escaped")
		}
	}
	if strings.Contains(status, host) || strings.Contains(status, string(r.target.Pin)) {
		t.Fatal("address in status")
	}
	if _, err := open(r.dir, host, 8443, certificate(t), nil); err == nil {
		t.Fatal("accepted replacement identity")
	}
	if err := os.Chmod(path, 0644); err != nil {
		t.Fatal(err)
	}
	if _, err := load(path, r.target); err == nil {
		t.Fatal("public record")
	}
	if err := os.Chmod(path, 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path, []byte("{}"), 0600); err != nil {
		t.Fatal(err)
	}
	if _, err := load(path, r.target); err == nil {
		t.Fatal("damaged record")
	}
	r.save = func(record) error { return io.ErrShortWrite }
	if _, err := r.Admin("revoke"); err == nil {
		t.Fatal("acknowledged failure")
	}
	r.poll(503)
}

func TestLANAndHTTP(t *testing.T) {
	r := newRig(t)
	h := handler{slot: r.Slot, lan: netip.MustParsePrefix("192.168.10.0/24"), pixel: netip.MustParseAddr("192.168.10.5")}
	bearer := r.claim.Credential
	post := func(addr, path string, body []byte, headers int, want int) {
		t.Helper()
		req := httptest.NewRequest("POST", path, bytes.NewReader(body))
		req.RemoteAddr = addr
		req.TLS = &tls.ConnectionState{Version: tls.VersionTLS13}
		req.Header.Set("Content-Type", "application/json")
		for range headers {
			req.Header.Add("Authorization", "Bearer "+string(bearer))
		}
		recorder := httptest.NewRecorder()
		h.ServeHTTP(recorder, req)
		if recorder.Code != want || want != 200 && recorder.Body.Len() != 0 || recorder.Header().Get("Cache-Control") != "no-store" {
			t.Fatalf("HTTP %d, want %d", recorder.Code, want)
		}
		// Only a challenge tells the Pixel which extra report fields Link decodes.
		if accepts := recorder.Header().Values(c.AcceptsHeader); (path == c.PollPath && want == 200) != (len(accepts) == 1 && accepts[0] == c.AcceptsAll) {
			t.Fatalf("%s %d: accepts %q", path, want, accepts)
		}
	}
	pixel := "192.168.10.5:40000"
	post("192.168.11.5:1234", c.PollPath, nil, 1, 401)
	post(pixel, c.PollPath+"?x", nil, 1, 400)
	post(pixel, c.PollPath, nil, 2, 400)
	post(pixel, c.PollPath, bytes.Repeat([]byte("x"), 1025), 1, 400)
	post(pixel, "/gateway/v1/confirm", nil, 1, 400)
	post(pixel, "/gateway/v1/supervised-claim", nil, 1, 400)

	// Only the Pixel's reserved address is served, even from inside the
	// LAN (remote traffic routed onto the LAN carries a LAN address), so
	// other home devices never consume the invitation, learn about the
	// pairing or use up the Pixel's request budget.
	i := r.invite()
	bearer = i.Invite
	h.requests, h.smsRequests = 0, 0
	others := []string{"192.168.10.3:1234", "192.168.10.1:443", "[::ffff:192.168.10.5]:1234", "[::ffff:192.168.10.3]:1234", "192.168.11.5:1234"}
	for _, other := range others {
		for range 100 {
			for _, path := range []string{c.ClaimPath, c.PollPath, c.ReportPath, c.VoicePath, c.SMSNextPath, c.SMSIncomingPath, "/x"} {
				post(other, path, wire(r.claim), 1, 401)
			}
		}
	}
	if r.Status().State != client.GatewayInvited || h.requests != 0 || h.smsRequests != 0 {
		t.Fatal("another host consumed the invitation or the Pixel's budget")
	}
	post(pixel, c.ClaimPath, wire(r.claim), 1, 202)
	post(pixel, c.ClaimPath, wire(r.claim), 1, 401)
	bearer = r.claim.Credential
	post(pixel, c.PollPath, wire(c.Poll{Binding: r.claim.Binding}), 1, 202)
	if _, code := r.Confirm(client.GatewayConfirmation{Code: r.Status().Claim.Code}); code != "" {
		t.Fatal(code)
	}
	post(pixel, c.PollPath, wire(c.Poll{Binding: r.claim.Binding}), 1, 200)
	// The paired Pixel's own credential from another address is refused too.
	for _, other := range others {
		post(other, c.PollPath, wire(c.Poll{Binding: r.claim.Binding}), 1, 401)
	}

	h.requests = 60
	post(pixel, c.PollPath, nil, 1, 429)
}

func TestGatewayLANBeforeOpeningSecrets(t *testing.T) {
	const badLAN = "invalid gateway home LAN prefix"
	const badPixel = "invalid Pixel address for gateway listener"
	for _, tc := range []struct{ lan, address, pixel, reason string }{
		{"192.168.0.0/13", "192.168.1.5", "192.168.1.6", badLAN},
		{"192.168.1.4/31", "192.168.1.5", "192.168.1.4", badLAN},
		{"192.168.1.4/30", "192.168.1.4", "192.168.1.5", badLAN},
		{"192.168.1.4/30", "192.168.1.7", "192.168.1.5", badLAN},
		{"192.168.1.4/30", "10.42.0.66", "192.168.1.5", badLAN},
		{"192.168.1.4/30", "192.168.1.5", "192.168.1.4", badPixel},
		{"192.168.1.4/30", "192.168.1.5", "192.168.1.7", badPixel},
		{"192.168.1.4/30", "192.168.1.5", "192.168.1.5", badPixel},
		{"192.168.1.4/30", "192.168.1.5", "100.64.0.1", badPixel},
	} {
		if _, err := prepare("", tc.address+":9443", tc.lan, netip.MustParseAddr(tc.pixel)); err == nil || err.Error() != tc.reason {
			t.Errorf("%+v: %v", tc, err)
		}
	}
}

// The JVM test drives this compiled test directly through private process
// pipes. Only the test socket connects to loopback. The TLS name is unchanged.
func TestPixelPeer(t *testing.T) {
	if os.Getenv("LINK_GATEWAY_PEER") != "1" {
		t.Skip("started by Gateway JVM interop test")
	}
	r := newRig(t)
	r.now = time.Now
	r.elapsed = bootTime
	h := &handler{slot: r.Slot, lan: netip.MustParsePrefix("127.0.0.0/8"), pixel: netip.MustParseAddr("127.0.0.1")}
	srv := httptest.NewUnstartedServer(h)
	srv.Config.ErrorLog = log.New(io.Discard, "", 0)
	srv.TLS = &tls.Config{Certificates: []tls.Certificate{r.cert}, MinVersion: tls.VersionTLS12}
	srv.StartTLS()
	defer srv.Close()
	r.target.Port = srv.Listener.Addr().(*net.TCPAddr).Port
	r.sip = true
	releases := apprelease.NewGateway(t.TempDir())
	r.Releases(releases)
	var sent <-chan error
	media := make(chan struct{}, 2)
	r.OnMediaReady(func(dialog c.Token) bool {
		if dialog != c.MediaDialog("outbound@fixture") {
			return false
		}
		select {
		case media <- struct{}{}:
		default:
		}
		return true
	})
	input := bufio.NewScanner(os.Stdin)
	for input.Scan() {
		command := input.Text()
		switch command {
		case "media-count":
			fmt.Fprintln(os.Stdout, len(media))
		case "sms-fixture":
			sent = r.offer(context.Background(), r.SelectSMS(), randomToken())
			fmt.Fprintln(os.Stdout, "waiting")
		case "sms-check":
			rows, err := r.SelectSMS().ListMessages(context.Background())
			if err != nil || len(rows) != 1 || rows[0].Body != strings.Repeat("雪🌎", 250) || <-sent != nil {
				t.Fatal("private exchange")
			}
			fmt.Fprintln(os.Stdout, "received")
		case "invite":
			// The owner's device API call. Each pairing in this scripted
			// session gets a fresh request budget; TestLANAndHTTP tests it.
			h.mu.Lock()
			h.requests, h.smsRequests = 0, 0
			h.mu.Unlock()
			out, code := r.Invite()
			if code != "" {
				t.Fatal("invite")
			}
			fmt.Fprintln(os.Stdout, out.Invitation)
		case "legacy":
			// The current pairing as the retired supervised trial left it on
			// Link's disk: marked, both switches off, no route until removed.
			r.mu.Lock()
			next := r.Slot.pair
			next.Supervised, next.Spent, next.Enabled = true, 3, c.Routes{}
			if r.commit(next) != nil {
				t.Fatal("legacy fixture")
			}
			r.mu.Unlock()
			fmt.Fprintln(os.Stdout, "legacy")
		case "compare":
			// What the Link app shows for the owner's one tap: code|name.
			st := r.Status()
			if st.State != client.GatewayClaimed || st.Claim == nil {
				t.Fatal("no claim waiting")
			}
			fmt.Fprintln(os.Stdout, st.Claim.Code+"|"+st.Claim.Name)
		case "seen":
			// What the Link app shows of the last report: version|last seen.
			st := r.Status()
			fmt.Fprintf(os.Stdout, "%s|%t\n", st.AppVersion, st.LastSeenAt != nil)
		case "manage":
			st, code := r.SetSwitches(client.GatewaySwitchesRequest{Management: &client.GatewayManagementPatch{
				Revision: r.Status().Management.Revision, Silent: ptr(true), Screen: ptr(true), Reapply: ptr(true),
			}})
			if code != "" {
				t.Fatal("management patch")
			}
			fmt.Fprintln(os.Stdout, st.Management.Revision)
		case "managed":
			m := r.Status().Management
			if m.Report == nil || m.Report.Revision != m.Revision || m.Report.Silent != client.GatewayManagementApplied ||
				m.Report.Screen != client.GatewayManagementChanged || m.Report.Media != client.GatewayManagementOff {
				t.Fatal("management report")
			}
			fmt.Fprintln(os.Stdout, "reported")
		case "radio":
			// What the Link app shows of the Pixel's reception, as JSON; null for none.
			raw, err := json.Marshal(r.Status().Radio)
			if err != nil {
				t.Fatal("radio")
			}
			fmt.Fprintln(os.Stdout, string(raw))
		case "select-for-fixture":
			// Link selects the voice route once at startup; later
			// pairings keep it.
			r.mu.Lock()
			if r.voice == nil {
				v := &Voice{Slot: r.Slot, source: &fakeSource{"192.168.10.5:32000", "one"}, publish: func(string, string) error { return nil }}
				if v.attach() != nil {
					t.Fatal("attach")
				}
			}
			r.mu.Unlock()
			fmt.Fprintln(os.Stdout, "selected")
		default:
			if spec, ok := strings.CutPrefix(command, "release "); ok {
				// The owner publishes a Gateway build: "release <code> <name> <size>".
				// Prints its SHA-256. The bytes are made up from the code.
				var code, size int
				var name string
				if n, err := fmt.Sscanf(spec, "%d %s %d", &code, &name, &size); n != 3 || err != nil || size < 4 {
					t.Fatal("release command")
				}
				rel, _ := gatewayAPK(t, releases, code, name, size)
				fmt.Fprintln(os.Stdout, rel.SHA256)
				continue
			}
			if code, ok := strings.CutPrefix(command, "confirm "); ok {
				// The owner's tap in the Link app (POST /v1/gateway/confirmation).
				if _, e := r.Confirm(client.GatewayConfirmation{Code: code}); e != "" {
					fmt.Fprintln(os.Stdout, string(e))
					continue
				}
				fmt.Fprintln(os.Stdout, "paired")
				continue
			}
			refuse, ok := strings.CutPrefix(command, "refuse ")
			if ok {
				if _, err := r.Admin(refuse); err == nil {
					t.Fatal("admin command accepted")
				}
				fmt.Fprintln(os.Stdout, "refused")
				continue
			}
			result, err := r.Admin(command)
			if err != nil {
				t.Fatal("admin command failed")
			}
			fmt.Fprintln(os.Stdout, result)
		}
	}
}

func TestPollDoesNotExtendAcceptedEvidence(t *testing.T) {
	r := newRig(t)
	r.pair()
	r.sip = true
	r.admin("calls on")
	r.admin("sms on")
	both := c.Routes{Calls: true, SMS: true}
	r.report(ready(r.poll(200)), both)
	r.ticks += 10 * time.Second
	r.poll(200)
	r.ticks += 10 * time.Second
	next := r.poll(200)
	r.ticks = c.ReportTTL - time.Nanosecond
	if r.Routes() != both {
		t.Fatal("new challenge discarded current evidence")
	}
	r.ticks++
	if r.Routes() != (c.Routes{}) || !strings.Contains(r.admin("status"), "audio unknown") {
		t.Fatal("new challenge extended expired evidence")
	}
	// Expiring the old report must not erase the still-current challenge.
	report := ready(next)
	report.Audio = c.Unavailable
	r.report(report, c.Routes{SMS: true})
	r.ticks += 20 * time.Second
	if r.Routes() != (c.Routes{}) {
		t.Fatal("replacement evidence outlived its own challenge")
	}
}

func TestPollFailureInvalidatesEvidenceAndChallenge(t *testing.T) {
	for _, failure := range []string{"wrong binding", "malformed", "superseded report", "invalid body"} {
		t.Run(failure, func(t *testing.T) {
			r := newRig(t)
			r.pair()
			r.admin("sms on")
			r.report(ready(r.poll(200)), c.Routes{SMS: true})
			next := r.poll(200)
			switch failure {
			case "wrong binding":
				r.request(c.PollPath, r.claim.Credential, wire(c.Poll{Binding: randomToken()}), 401)
			case "malformed":
				r.request(c.PollPath, r.claim.Credential, []byte("{}"), 400)
			case "superseded report":
				old := next
				next = r.poll(200)
				r.request(c.ReportPath, r.claim.Credential, wire(ready(old)), 409)
			case "invalid body":
				r.exchange(c.PollPath, r.claim.Credential, nil, false)
			}
			if r.Routes().SMS {
				t.Fatal("failed exchange retained readiness")
			}
			r.request(c.ReportPath, r.claim.Credential, wire(ready(next)), 409)
		})
	}
}
