package apprelease

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"io"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

var t0 = time.Date(2026, 12, 10, 21, 4, 5, 0, time.UTC)

// fakeAPK writes a file with a zip header and returns its path and content.
func fakeAPK(t *testing.T, body string) (string, []byte) {
	t.Helper()
	data := append([]byte("PK\x03\x04"), []byte(body)...)
	p := filepath.Join(t.TempDir(), "app-release.apk")
	if err := os.WriteFile(p, data, 0o644); err != nil {
		t.Fatal(err)
	}
	return p, data
}

func sum(b []byte) string {
	h := sha256.Sum256(b)
	return hex.EncodeToString(h[:])
}

func listDir(t *testing.T, dir string) []string {
	t.Helper()
	entries, err := os.ReadDir(dir)
	if err != nil {
		t.Fatal(err)
	}
	var names []string
	for _, e := range entries {
		names = append(names, e.Name())
	}
	sort.Strings(names)
	return names
}

func TestEmptyStoreHasNothingPublished(t *testing.T) {
	s := New(t.TempDir())
	if _, err := s.Current(); !errors.Is(err, ErrNotPublished) {
		t.Fatalf("Current() = %v, want ErrNotPublished", err)
	}
	if _, _, err := s.Open(); !errors.Is(err, ErrNotPublished) {
		t.Fatalf("Open() = %v, want ErrNotPublished", err)
	}
}

func TestPublishWritesManifestAndContentAddressedAPK(t *testing.T) {
	state := t.TempDir()
	s := New(state)
	apk, data := fakeAPK(t, "first build")
	rel, err := s.Publish(PublishRequest{APKPath: apk, VersionCode: 41, VersionName: " 0.2.0 ", Notes: "Line one\r\nLine two\n", Now: t0.Add(300 * time.Millisecond)})
	if err != nil {
		t.Fatal(err)
	}
	want := contract.AndroidAppRelease{
		VersionCode: 41, VersionName: "0.2.0", SizeBytes: int64(len(data)), SHA256: sum(data),
		ReleaseNotes: "Line one\nLine two", PublishedAt: t0, DownloadPath: contract.PathAppAndroidAPK,
	}
	if rel != want {
		t.Fatalf("release = %+v\nwant %+v", rel, want)
	}
	got, err := s.Current()
	if err != nil || got != want {
		t.Fatalf("Current() = %+v, %v", got, err)
	}
	if names := listDir(t, s.Dir()); strings.Join(names, ",") != ".publish.lock,link-"+sum(data)+".apk,manifest.json" {
		t.Fatalf("release dir holds %v", names)
	}
	for _, p := range []string{filepath.Join(state, "app"), s.Dir()} {
		if st, _ := os.Stat(p); st.Mode().Perm() != 0o700 {
			t.Errorf("%s mode %v, want 0700", p, st.Mode().Perm())
		}
	}
	for _, n := range []string{"manifest.json", "link-" + sum(data) + ".apk"} {
		if st, _ := os.Stat(filepath.Join(s.Dir(), n)); st.Mode().Perm() != 0o600 {
			t.Errorf("%s mode %v, want 0600", n, st.Mode().Perm())
		}
	}
	f, opened, err := s.Open()
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	b, _ := io.ReadAll(f)
	if !bytes.Equal(b, data) || opened != want {
		t.Fatalf("Open() served other bytes or release")
	}
}

func TestPublishRefusesOlderOrSameVersionUnlessForced(t *testing.T) {
	s := New(t.TempDir())
	apk1, _ := fakeAPK(t, "v41")
	if _, err := s.Publish(PublishRequest{APKPath: apk1, VersionCode: 41, VersionName: "0.2.0", Now: t0}); err != nil {
		t.Fatal(err)
	}
	apk2, data2 := fakeAPK(t, "v40")
	for _, code := range []int{40, 41} {
		if _, err := s.Publish(PublishRequest{APKPath: apk2, VersionCode: code, VersionName: "0.1.9", Now: t0}); !errors.Is(err, ErrNotNewer) {
			t.Fatalf("publish %d over 41: %v, want ErrNotNewer", code, err)
		}
	}
	if cur, _ := s.Current(); cur.VersionCode != 41 {
		t.Fatalf("a refused publish changed the release to %d", cur.VersionCode)
	}
	// A forced publish (server-side rollback) replaces it and removes the old APK.
	rel, err := s.Publish(PublishRequest{APKPath: apk2, VersionCode: 40, VersionName: "0.1.9", Force: true, Now: t0})
	if err != nil {
		t.Fatal(err)
	}
	if rel.VersionCode != 40 || rel.SHA256 != sum(data2) {
		t.Fatalf("forced release = %+v", rel)
	}
	if names := listDir(t, s.Dir()); strings.Join(names, ",") != ".publish.lock,link-"+sum(data2)+".apk,manifest.json" {
		t.Fatalf("old apk not removed: %v", names)
	}
}

func TestPublishValidatesInputBeforeWriting(t *testing.T) {
	state := t.TempDir()
	s := New(state)
	apk, _ := fakeAPK(t, "ok")
	notZip := filepath.Join(t.TempDir(), "x.apk")
	_ = os.WriteFile(notZip, []byte("hello world"), 0o600)
	empty := filepath.Join(t.TempDir(), "empty.apk")
	_ = os.WriteFile(empty, nil, 0o600)
	cases := []struct {
		name string
		req  PublishRequest
	}{
		{"version code 0", PublishRequest{APKPath: apk, VersionCode: 0, VersionName: "1"}},
		{"no version name", PublishRequest{APKPath: apk, VersionCode: 1, VersionName: "  "}},
		{"long version name", PublishRequest{APKPath: apk, VersionCode: 1, VersionName: strings.Repeat("9", 65)}},
		{"control char in notes", PublishRequest{APKPath: apk, VersionCode: 1, VersionName: "1", Notes: "bell\a"}},
		{"long notes", PublishRequest{APKPath: apk, VersionCode: 1, VersionName: "1", Notes: strings.Repeat("x", 4001)}},
		{"missing file", PublishRequest{APKPath: filepath.Join(state, "nope.apk"), VersionCode: 1, VersionName: "1"}},
		{"directory", PublishRequest{APKPath: state, VersionCode: 1, VersionName: "1"}},
		{"not a zip", PublishRequest{APKPath: notZip, VersionCode: 1, VersionName: "1"}},
		{"empty", PublishRequest{APKPath: empty, VersionCode: 1, VersionName: "1"}},
	}
	for _, c := range cases {
		if _, err := s.Publish(c.req); err == nil {
			t.Errorf("%s: publish accepted", c.name)
		}
	}
	if _, err := s.Current(); !errors.Is(err, ErrNotPublished) {
		t.Fatalf("a refused publish left a release: %v", err)
	}
}

func TestOpenedDownloadSurvivesAPublish(t *testing.T) {
	s := New(t.TempDir())
	apk1, data1 := fakeAPK(t, strings.Repeat("a", 4096))
	if _, err := s.Publish(PublishRequest{APKPath: apk1, VersionCode: 1, VersionName: "1", Now: t0}); err != nil {
		t.Fatal(err)
	}
	f, rel, err := s.Open()
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	head := make([]byte, 100)
	if _, err := io.ReadFull(f, head); err != nil {
		t.Fatal(err)
	}
	apk2, data2 := fakeAPK(t, strings.Repeat("b", 5000))
	rel2, err := s.Publish(PublishRequest{APKPath: apk2, VersionCode: 2, VersionName: "2", Now: t0})
	if err != nil {
		t.Fatal(err)
	}
	rest, _ := io.ReadAll(f)
	if got := append(head, rest...); !bytes.Equal(got, data1) || rel.SHA256 != sum(data1) {
		t.Fatal("the running download changed when a new release was published")
	}
	f2, cur, err := s.Open()
	if err != nil {
		t.Fatal(err)
	}
	defer f2.Close()
	b2, _ := io.ReadAll(f2)
	if cur != rel2 || !bytes.Equal(b2, data2) {
		t.Fatal("the next download is not the new release")
	}
}

func TestInterruptedPublishLeavesTheOldReleaseServed(t *testing.T) {
	s := New(t.TempDir())
	apk, data := fakeAPK(t, "v1")
	rel, err := s.Publish(PublishRequest{APKPath: apk, VersionCode: 1, VersionName: "1", Now: t0})
	if err != nil {
		t.Fatal(err)
	}
	// What a crash half-way leaves: a temp APK, a newer stored APK without
	// a manifest pointing at it, and a temp manifest.
	_ = os.WriteFile(filepath.Join(s.Dir(), ".apk-123.tmp"), []byte("PK\x03\x04partial"), 0o600)
	_ = os.WriteFile(filepath.Join(s.Dir(), "link-"+strings.Repeat("e", 64)+".apk"), []byte("PK\x03\x04next"), 0o600)
	_ = os.WriteFile(filepath.Join(s.Dir(), ".manifest.json-9.tmp"), []byte("{"), 0o600)
	f, cur, err := s.Open()
	if err != nil {
		t.Fatal(err)
	}
	b, _ := io.ReadAll(f)
	f.Close()
	if cur != rel || !bytes.Equal(b, data) {
		t.Fatal("leftovers of an interrupted publish changed what is served")
	}
	// The next publish cleans them up.
	apk2, data2 := fakeAPK(t, "v2")
	if _, err := s.Publish(PublishRequest{APKPath: apk2, VersionCode: 2, VersionName: "2", Now: t0}); err != nil {
		t.Fatal(err)
	}
	if names := listDir(t, s.Dir()); strings.Join(names, ",") != ".publish.lock,link-"+sum(data2)+".apk,manifest.json" {
		t.Fatalf("leftovers not cleaned: %v", names)
	}
}

func TestOpenRefusesAnAPKThatDoesNotMatchTheManifest(t *testing.T) {
	s := New(t.TempDir())
	apk, data := fakeAPK(t, "v1")
	if _, err := s.Publish(PublishRequest{APKPath: apk, VersionCode: 1, VersionName: "1", Now: t0}); err != nil {
		t.Fatal(err)
	}
	p := filepath.Join(s.Dir(), "link-"+sum(data)+".apk")
	if err := os.WriteFile(p, []byte("PK\x03\x04truncated-or-grown"), 0o600); err != nil {
		t.Fatal(err)
	}
	if _, _, err := s.Open(); err == nil {
		t.Fatal("Open served an APK whose size differs from the manifest")
	}
	_ = os.Remove(p)
	if _, _, err := s.Open(); err == nil || errors.Is(err, ErrNotPublished) {
		t.Fatalf("Open with the APK missing = %v, want an error other than not published", err)
	}
}

func TestCorruptManifestIsAnErrorAndNeedsForce(t *testing.T) {
	s := New(t.TempDir())
	if err := os.MkdirAll(s.Dir(), 0o700); err != nil {
		t.Fatal(err)
	}
	_ = os.WriteFile(filepath.Join(s.Dir(), "manifest.json"), []byte(`{"version_code":1}`), 0o600)
	if _, err := s.Current(); err == nil || errors.Is(err, ErrNotPublished) {
		t.Fatalf("Current() = %v, want a manifest error", err)
	}
	apk, _ := fakeAPK(t, "v1")
	if _, err := s.Publish(PublishRequest{APKPath: apk, VersionCode: 1, VersionName: "1", Now: t0}); err == nil {
		t.Fatal("publish over a corrupt manifest without --force")
	}
	if _, err := s.Publish(PublishRequest{APKPath: apk, VersionCode: 1, VersionName: "1", Force: true, Now: t0}); err != nil {
		t.Fatal(err)
	}
}

// Link Gateway's releases live apart from the Link app's: their own
// directory, file names and download path, and the Gateway's version rule.
// A publish of one never changes, serves or removes the other.
func TestGatewayReleasesAreApartFromTheLinkApp(t *testing.T) {
	state := t.TempDir()
	link, gateway := New(state), NewGateway(state)
	if link.Gateway() || !gateway.Gateway() || link.Dir() == gateway.Dir() || gateway.Dir() != filepath.Join(state, "app", "gateway") {
		t.Fatal("stores not apart")
	}
	linkAPK, linkData := fakeAPK(t, "link app")
	if _, err := link.Publish(PublishRequest{APKPath: linkAPK, VersionCode: 30, VersionName: "0.9.0", Now: t0}); err != nil {
		t.Fatal(err)
	}
	if _, err := gateway.Current(); !errors.Is(err, ErrNotPublished) {
		t.Fatalf("the Link app's release shows as the Gateway's: %v", err)
	}
	gwAPK, gwData := fakeAPK(t, "gateway")
	rel, err := gateway.Publish(PublishRequest{APKPath: gwAPK, VersionCode: 16, VersionName: "0.12.0", Notes: "Updates itself", Now: t0})
	if err != nil {
		t.Fatal(err)
	}
	want := contract.AndroidAppRelease{VersionCode: 16, VersionName: "0.12.0", SizeBytes: int64(len(gwData)), SHA256: sum(gwData),
		ReleaseNotes: "Updates itself", PublishedAt: t0, DownloadPath: "/gateway/v1/release/apk"}
	if rel != want {
		t.Fatalf("release = %+v", rel)
	}
	if names := listDir(t, gateway.Dir()); strings.Join(names, ",") != ".publish.lock,gateway-"+sum(gwData)+".apk,manifest.json" {
		t.Fatalf("gateway files: %v", names)
	}
	// A lower Gateway version code is fine: the Link app's numbers are its own.
	if cur, err := link.Current(); err != nil || cur.VersionCode != 30 || cur.SHA256 != sum(linkData) {
		t.Fatalf("the Gateway publish changed the Link app's release: %+v %v", cur, err)
	}
	f, got, err := gateway.Open()
	if err != nil || got != want {
		t.Fatalf("Open() = %+v, %v", got, err)
	}
	b, _ := io.ReadAll(f)
	f.Close()
	if !bytes.Equal(b, gwData) {
		t.Fatal("served other bytes")
	}
	if w := Wire(got); !w.Valid() || w.VersionCode != 16 || w.VersionName != "0.12.0" || w.SizeBytes != int64(len(gwData)) || w.SHA256 != sum(gwData) {
		t.Fatalf("wire %+v", w)
	}
	// A newer Link app release leaves the Gateway's APK in place.
	linkAPK2, _ := fakeAPK(t, "link app 2")
	if _, err := link.Publish(PublishRequest{APKPath: linkAPK2, VersionCode: 31, VersionName: "0.9.1", Now: t0}); err != nil {
		t.Fatal(err)
	}
	if _, _, err := gateway.Open(); err != nil {
		t.Fatalf("the Link app's publish removed the Gateway's APK: %v", err)
	}
	// Increasing version codes, as for the Link app.
	if _, err := gateway.Publish(PublishRequest{APKPath: gwAPK, VersionCode: 16, VersionName: "0.12.0", Now: t0}); !errors.Is(err, ErrNotNewer) {
		t.Fatalf("same version code: %v", err)
	}
}

func TestGatewayPublishFollowsTheGatewayRules(t *testing.T) {
	s := NewGateway(t.TempDir())
	apk, _ := fakeAPK(t, "gateway")
	for _, req := range []PublishRequest{
		{APKPath: apk, VersionCode: 16, VersionName: "0.12"},
		{APKPath: apk, VersionCode: 16, VersionName: "v0.12.0"},
		{APKPath: apk, VersionCode: 16, VersionName: "0.12.0-release-candidate"},
		{APKPath: apk, VersionCode: 16, VersionName: "0.12.0 beta"},
		{APKPath: apk, VersionCode: 2100000001, VersionName: "0.12.0"},
	} {
		if _, err := s.Publish(req); err == nil {
			t.Errorf("%d %q accepted", req.VersionCode, req.VersionName)
		}
	}
	if _, err := s.Current(); !errors.Is(err, ErrNotPublished) {
		t.Fatal("a refused publish left a release")
	}
	if _, err := s.Publish(PublishRequest{APKPath: apk, VersionCode: 2100000000, VersionName: " 999.999.999 "}); err != nil {
		t.Fatal(err)
	}
	// A manifest that points at the Link app's download path is not the Gateway's.
	b, _ := os.ReadFile(filepath.Join(s.Dir(), "manifest.json"))
	bad := bytes.Replace(b, []byte("/gateway/v1/release/apk"), []byte(contract.PathAppAndroidAPK), 1)
	if err := os.WriteFile(filepath.Join(s.Dir(), "manifest.json"), bad, 0o600); err != nil {
		t.Fatal(err)
	}
	if _, err := s.Current(); err == nil || errors.Is(err, ErrNotPublished) {
		t.Fatalf("Current() = %v", err)
	}
	// Nor does the Link app accept a Gateway manifest.
	link := New(filepath.Dir(filepath.Dir(s.Dir())))
	if err := os.MkdirAll(link.Dir(), 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(link.Dir(), "manifest.json"), b, 0o600); err != nil {
		t.Fatal(err)
	}
	if _, err := link.Current(); err == nil || errors.Is(err, ErrNotPublished) {
		t.Fatalf("Link app Current() = %v", err)
	}
}
