package contract

import (
	"errors"
	"time"
	"unicode"
	"unicode/utf8"
)

// ---------------------------------------------------------------------------
// Android app updates (GET /v1/app/android, GET /v1/app/android/apk)
//
// The service hands out the latest Android APK that was published on the
// container with `link-callsvc app publish`. The app compares VersionCode
// with its own, downloads the APK, checks SizeBytes and SHA256 and that the
// APK is signed like the installed app, and installs it. The iPhone app is
// distributed through TestFlight and does not use these endpoints.

// AndroidAPKContentType is the Content-Type of GET /v1/app/android/apk.
const AndroidAPKContentType = "application/vnd.android.package-archive"

// Android release limits.
const (
	// MaxAndroidAPKBytes caps a published APK.
	MaxAndroidAPKBytes = 200 << 20
	// MaxAndroidVersionNameLength caps version_name (runes).
	MaxAndroidVersionNameLength = 64
	// MaxReleaseNotesLength caps release_notes (runes).
	MaxReleaseNotesLength = 4000
)

// AndroidAppRelease is GET /v1/app/android: the Android APK published last.
// 404 not_found when none is published.
type AndroidAppRelease struct {
	// VersionCode is the APK's android:versionCode (at least 1). The app
	// offers the update when it is higher than its own.
	VersionCode int `json:"version_code"`
	// VersionName is the APK's android:versionName, e.g. "0.3.0".
	VersionName string `json:"version_name"`
	// SizeBytes is the APK's exact size.
	SizeBytes int64 `json:"size_bytes"`
	// SHA256 is the APK's SHA-256 as 64 lowercase hex digits; also the
	// download's ETag (quoted).
	SHA256 string `json:"sha256"`
	// ReleaseNotes is plain text for people, possibly with newlines, and may
	// be empty.
	ReleaseNotes string    `json:"release_notes"`
	PublishedAt  time.Time `json:"published_at"`
	// DownloadPath is the APK's path on this server: PathAppAndroidAPK.
	DownloadPath string `json:"download_path"`
}

// Validate checks a release as the service stores and serves it.
func (r AndroidAppRelease) Validate() error {
	switch {
	case r.VersionCode < 1:
		return errors.New("version_code must be at least 1")
	case !validText(r.VersionName, MaxAndroidVersionNameLength):
		return errors.New("version_name must be 1-64 printable characters")
	case r.SizeBytes < 1 || r.SizeBytes > MaxAndroidAPKBytes:
		return errors.New("size_bytes out of range")
	case !ValidSHA256Hex(r.SHA256):
		return errors.New("sha256 must be 64 lowercase hex digits")
	case !ValidReleaseNotes(r.ReleaseNotes):
		return errors.New("release_notes must be at most 4000 characters of text")
	case r.PublishedAt.IsZero():
		return errors.New("published_at missing")
	case r.DownloadPath != PathAppAndroidAPK:
		return errors.New("download_path must be " + PathAppAndroidAPK)
	}
	return nil
}

// ValidSHA256Hex reports whether s is a SHA-256 in lowercase hex.
func ValidSHA256Hex(s string) bool {
	if len(s) != 64 {
		return false
	}
	for i := 0; i < len(s); i++ {
		c := s[i]
		if (c < '0' || c > '9') && (c < 'a' || c > 'f') {
			return false
		}
	}
	return true
}

// ValidReleaseNotes accepts empty notes or up to MaxReleaseNotesLength runes
// of text: newlines and tabs are allowed, other control characters are not.
func ValidReleaseNotes(s string) bool {
	if !utf8.ValidString(s) || utf8.RuneCountInString(s) > MaxReleaseNotesLength {
		return false
	}
	for _, r := range s {
		if r == '\n' || r == '\t' {
			continue
		}
		if unicode.IsControl(r) || r == unicode.ReplacementChar {
			return false
		}
	}
	return true
}
