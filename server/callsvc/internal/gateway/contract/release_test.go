package contract

import (
	"fmt"
	"log/slog"
	"strings"
	"testing"
)

// The release and download fixtures are shared with the Pixel's decoder.
func TestReleaseMessages(t *testing.T) {
	rel := message[Release](t, "release")
	if rel.VersionCode != 16 || rel.VersionName != "0.12.0" || rel.SizeBytes != 31457280 || len(rel.SHA256) != 64 {
		t.Fatalf("%+v", rel)
	}
	d := message[Download](t, "download")
	if d.Binding != message[Poll](t, "poll").Binding || d.SHA256 != rel.SHA256 {
		t.Fatal("download names another pairing or release")
	}
	raw, down := string(fixture(t, "release.json")), string(fixture(t, "download.json"))
	upper := strings.ToUpper(rel.SHA256)
	for _, bad := range []string{
		strings.Replace(raw, `"versionCode":16`, `"versionCode":0`, 1),
		strings.Replace(raw, `"versionCode":16`, `"versionCode":2100000001`, 1),
		strings.Replace(raw, `"versionCode":16`, `"versionCode":16.0`, 1),
		strings.Replace(raw, `"versionCode":16`, `"versionCode":"16"`, 1),
		strings.Replace(raw, `"0.12.0"`, `"0.12"`, 1),
		strings.Replace(raw, `"0.12.0"`, `""`, 1),
		strings.Replace(raw, `"sizeBytes":31457280`, `"sizeBytes":0`, 1),
		strings.Replace(raw, `"sizeBytes":31457280`, `"sizeBytes":209715201`, 1),
		strings.Replace(raw, rel.SHA256, upper, 1),
		strings.Replace(raw, rel.SHA256, rel.SHA256[:63], 1),
		strings.Replace(raw, `,"sha256"`, `,"notes":"","sha256"`, 1),
		strings.Replace(raw, `"versionCode":16,"versionName":"0.12.0"`, `"versionName":"0.12.0","versionCode":16`, 1),
		strings.Replace(raw, `"sizeBytes"`, `"size"`, 1),
		raw + " ",
	} {
		if r, err := Decode[Release]([]byte(bad)); err != ErrInvalid || r != (Release{}) {
			t.Errorf("release %s accepted", bad)
		}
	}
	for _, bad := range []string{
		strings.Replace(down, rel.SHA256, upper, 1),
		strings.Replace(down, `"binding":"`, `"binding":"x`, 1),
		strings.Replace(down, `,"sha256":"`+rel.SHA256+`"`, ``, 1),
		`{"sha256":"` + rel.SHA256 + `","binding":"` + string(d.Binding) + `"}`,
	} {
		if v, err := Decode[Download]([]byte(bad)); err != ErrInvalid || v != (Download{}) {
			t.Errorf("download %s accepted", bad)
		}
	}
	// A debug build's version is still a Gateway version; the largest APK fits.
	max := Release{VersionCode: MaxVersionCode, VersionName: "999.999.999-dev", SizeBytes: MaxAPKBytes, SHA256: rel.SHA256}
	if b, err := Encode(max); err != nil || len(b) > MaxBytes {
		t.Fatal("largest release")
	}
	// The binding never reaches a log.
	var out strings.Builder
	slog.New(slog.NewJSONHandler(&out, nil)).Info("x", "download", d, "release", rel)
	if strings.Contains(out.String(), string(d.Binding)) || strings.Contains(fmt.Sprint(d.Binding), string(d.Binding)) {
		t.Fatal("binding logged")
	}
}
