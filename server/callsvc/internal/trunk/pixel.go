package trunk

import (
	"context"
	"crypto/md5"
	"encoding/hex"
	"encoding/json"
	"net/netip"
	"regexp"
	"strconv"
	"strings"
	"time"

	c "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
)

// Pixel observes Asterisk 22's registrar and OPTIONS result together. The
// contacts table abbreviates the URI. Join it to the full dynamic record
// by AoR and Asterisk's URI hash. Never log either command's output.
type Pixel struct {
	Binary                        string
	ControlSocket                 string
	IP                            netip.Addr
	Run                           Runner
	last                          contact
	observed, deadline, qualified time.Duration
	hasProof                      bool
}

type contact struct {
	peer, id, call, rtt string
	expires             int64
}

var contactURI = regexp.MustCompile(`(?i)^sips?:([a-z0-9._+-]+)@([0-9.:]+);transport=tls(?:;ob)?$`)

func readContact(account string, ip netip.Addr, database, table string) (contact, bool) {
	var result contact
	// A partial CLI reply may hide another contact for the same AoR.
	dbRows, tableRows := 0, 0
	prefix := "/registrar/contact/" + account + ";@"
	for _, line := range strings.Split(database, "\n") {
		if strings.HasPrefix(line, "/registrar/contact/") {
			dbRows++
		}
		if !strings.HasPrefix(line, prefix) {
			continue
		}
		key, raw, ok := strings.Cut(line, ":")
		var row struct {
			Endpoint, URI string
			Expires       int64  `json:"expiration_time,string"`
			Call          string `json:"call_id"`
			Prune         string `json:"prune_on_boot"`
		}
		if !ok || result.id != "" || json.Unmarshal([]byte(raw), &row) != nil || row.Endpoint != account ||
			row.Call == "" || row.Prune != "yes" {
			return contact{}, false
		}
		hash := md5.Sum([]byte(row.URI)) // Registrar key format, never used for authentication.
		id := hex.EncodeToString(hash[:])
		match := contactURI.FindStringSubmatch(row.URI)
		if strings.TrimSpace(key) != prefix+id || match == nil || match[1] != account {
			return contact{}, false
		}
		peer, err := netip.ParseAddrPort(match[2])
		if err != nil || peer.Addr() != ip || peer.Port() == 0 || !ip.IsPrivate() || !ip.Is4() {
			return contact{}, false
		}
		result = contact{peer: peer.String(), id: id, call: row.Call, expires: row.Expires}
	}
	if result.id == "" || !strings.HasSuffix(strings.TrimSpace(database), "\n"+strconv.Itoa(dbRows)+" results found.") {
		return contact{}, false
	}
	for _, line := range strings.Split(table, "\n") {
		f := strings.Fields(line)
		if len(f) < 2 || f[0] != "Contact:" || strings.HasPrefix(f[1], "<") {
			continue
		}
		tableRows++
		if !strings.HasPrefix(f[1], account+"/") {
			continue
		}
		if len(f) != 5 || f[2] != result.id[:10] || f[3] != "Avail" || result.rtt != "" {
			return contact{}, false
		}
		rtt, err := strconv.ParseFloat(f[4], 64)
		if err != nil || !(rtt > 0 && rtt <= 3000) {
			return contact{}, false
		}
		result.rtt = f[4]
	}
	return result, result.rtt != "" && strings.HasSuffix(strings.TrimSpace(table), "\nObjects found: "+strconv.Itoa(tableRows))
}

// Bound a grant by both Asterisk's absolute expiry and elapsed time. The
// CLI has no OPTIONS timestamp. Require a *change* of RTT since the previous
// observation, never refresh a cached Avail row by reading it again.
func (p *Pixel) observe(account string, next contact, now time.Time, ticks time.Duration) bool {
	remaining := time.Unix(next.expires, 0).Sub(now)
	if next.id == "" || remaining <= 0 || remaining > c.RegisterSeconds*time.Second || ticks < p.observed {
		p.last = contact{}
		p.hasProof = false
		return false
	}
	same := p.last.id == next.id && p.last.call == next.call
	if !same || ticks-p.observed >= c.ReportTTL {
		p.hasProof = false
	} else if next.rtt != p.last.rtt {
		p.hasProof = true
		p.qualified = p.observed
	}
	if !same || next.expires != p.last.expires {
		p.deadline = ticks + remaining
	}
	p.last = next
	p.observed = ticks
	reg := c.Registration{Account: account, Authenticated: true, LifetimeSeconds: c.RegisterSeconds,
		Age: c.RegisterSeconds*time.Second - (p.deadline - ticks), Reachable: p.hasProof, QualifyAge: ticks - p.qualified}
	return c.Registered(account, []c.Registration{reg})
}

// Called serially under the pairing lock. An empty peer always closes admission.
func (p *Pixel) Check(account string, elapsed func() time.Duration) (peer, id string) {
	ctx, cancel := context.WithTimeout(context.Background(), 1500*time.Millisecond)
	defer cancel()
	db, err := runAsteriskCLI(ctx, p.Binary, p.ControlSocket, p.Run, "database show registrar/contact")
	var table []byte
	var other error
	if err == nil {
		table, other = runAsteriskCLI(ctx, p.Binary, p.ControlSocket, p.Run, "pjsip show contacts")
	}
	next, ok := readContact(account, p.IP, string(db), string(table))
	if !ok || err != nil || other != nil {
		next = contact{}
	}
	if !p.observe(account, next, time.Now(), elapsed()) {
		return "", ""
	}
	return next.peer, next.id + "/" + next.call
}
