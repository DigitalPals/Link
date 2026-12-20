package contract

import (
	"log/slog"

	client "github.com/DigitalPals/link/server/callsvc/contract"
)

// Gateway updates (README.md, "Updates"). The paired Pixel asks Link for
// the Gateway release published with `link-callsvc app publish --app
// gateway`, kept apart from the Link app's, and downloads its APK. Both
// requests carry the pairing's credential as the bearer and its binding in
// the body, like a poll.
const (
	ReleasePath    = "/gateway/v1/release"
	ReleaseAPKPath = "/gateway/v1/release/apk"

	// APKContentType is the Content-Type of the APK download.
	APKContentType = client.AndroidAPKContentType
	// MaxAPKBytes caps a published Gateway APK, like the Link app's.
	MaxAPKBytes = client.MaxAndroidAPKBytes
	// MaxVersionCode is Android's highest versionCode.
	MaxVersionCode = 2100000000
)

func (Release) LogValue() slog.Value  { return slog.StringValue("[release]") }
func (Download) LogValue() slog.Value { return slog.StringValue("[download]") }

// Release is Link's answer to POST ReleasePath: the published Gateway
// build. The Pixel installs it only when VersionCode is above its own and
// the downloaded APK has exactly SizeBytes bytes and this SHA256, its own
// package, this version and its own signer. Nothing here is secret.
type Release struct {
	VersionCode int64  `json:"versionCode"`
	VersionName string `json:"versionName"`
	SizeBytes   int64  `json:"sizeBytes"`
	SHA256      string `json:"sha256"`
}

func (r Release) wire() any { return r }

func (r Release) Valid() bool {
	return r.VersionCode >= 1 && r.VersionCode <= MaxVersionCode && client.GatewayAppVersion(r.VersionName) &&
		r.SizeBytes >= 1 && r.SizeBytes <= MaxAPKBytes && client.ValidSHA256Hex(r.SHA256)
}

type download[T ~string] struct {
	Binding T      `json:"binding"`
	SHA256  string `json:"sha256"`
}

// Download is the body of POST ReleaseAPKPath: the pairing's binding and
// the SHA256 of the release the Pixel decided to fetch. Link answers 409
// when another release has been published since, so a download never
// mixes two releases or fetches one the Pixel didn't check.
type Download download[Token]

func (d Download) wire() any { return download[string]{string(d.Binding), d.SHA256} }

func (d Download) Valid() bool { return d.Binding.Valid() && client.ValidSHA256Hex(d.SHA256) }
