package trunk

import (
	"crypto/md5"
	"fmt"
	"net/netip"
	"strings"
	"testing"
	"time"
)

func TestPixelContactAndQualification(t *testing.T) {
	a := "pixel-" + strings.Repeat("a", 32)
	ip := netip.MustParseAddr("192.168.10.5")
	uri := "sip:" + a + "@" + ip.String() + ":32000;transport=TLS"
	hash := fmt.Sprintf("%x", md5.Sum([]byte(uri)))
	db := fmt.Sprintf(`/registrar/contact/%s;@%s: {"endpoint":"%s","uri":"%s","expiration_time":"1300","prune_on_boot":"yes","call_id":"opaque"}`, a, hash, a, uri) + "\n1 results found.\n"
	table := fmt.Sprintf("  Contact:  %s/sip:pixel-aaaa %s Avail  1.235\n\nObjects found: 1\n", a, hash[:10])
	row, ok := readContact(a, ip, db, table)
	if !ok || row.peer != "192.168.10.5:32000" {
		t.Fatal("current contact unreadable")
	}
	// Asterisk can register a valid credential over UDP. Even a qualified
	// contact with a matching registrar hash must have the paired TLS URI.
	for _, wrong := range []string{
		strings.Replace(uri, a, "other", 1),
		strings.TrimSuffix(uri, ";transport=TLS"),
		strings.Replace(uri, "TLS", "udp", 1),
		strings.Replace(uri, "TLS", "tcp", 1),
	} {
		wrongHash := fmt.Sprintf("%x", md5.Sum([]byte(wrong)))
		wrongDB := strings.NewReplacer(uri, wrong, hash, wrongHash).Replace(db)
		if _, ok := readContact(a, ip, wrongDB, strings.Replace(table, hash[:10], wrongHash[:10], 1)); ok {
			t.Fatal("accepted a different user or non-TLS contact")
		}
	}
	for _, bad := range []string{"", strings.Split(db, "\n")[0], db + "\n" + db, strings.ReplaceAll(db, ";transport=TLS", ";transport=tcp"),
		strings.ReplaceAll(db, "yes", "no"), strings.ReplaceAll(db, "opaque", ""), strings.ReplaceAll(db, a, a+"0"), db + "!"} {
		if _, ok := readContact(a, ip, bad, table); ok {
			t.Fatal("bad registrar accepted")
		}
	}
	for _, bad := range []string{"", strings.Split(table, "\n")[0], table + "\n" + table, strings.ReplaceAll(table, "Avail", "Unavail"), strings.ReplaceAll(table, "1.235", "nan"), strings.ReplaceAll(table, hash[:10], "12345")} {
		if _, ok := readContact(a, ip, db, bad); ok {
			t.Fatal("bad qualification accepted")
		}
	}
	if _, ok := readContact(a, netip.MustParseAddr("192.168.10.6"), db, table); ok {
		t.Fatal("wrong peer")
	}
	p := Pixel{}
	observe := func(tick int, rtt string, want bool) {
		t.Helper()
		row.rtt = rtt
		if p.observe(a, row, time.Unix(1000, 0), time.Duration(tick)*time.Second) != want {
			t.Fatalf("evidence at %d", tick)
		}
	}
	observe(0, "1", false)
	observe(10, "2", true)
	observe(29, "2", true)
	observe(30, "2", false)
	observe(31, "3", true)
	observe(32, "4", true)
	row.call = "replacement"
	observe(33, "5", false)
	observe(34, "6", true)
	observe(33, "7", false)
	row.expires = 1301
	observe(35, "8", false)
	row.expires = 1090
	observe(36, "9", false)
	for sec := 46; sec < 126; sec += 10 {
		observe(sec, fmt.Sprint(sec), true)
	}
	observe(126, "100", false)
}
