package receptionist

import (
	"errors"
	"fmt"
	"os"
	"slices"
	"strings"
)

// Fixed trusted OpenAI Realtime host and allowlisted API versions.
const (
	DefaultOpenAIKeyFile  = "/etc/link/secrets/callsvc/openai-api-key"
	LiveAPIHost           = "api.openai.com"
	DefaultLiveAPIVersion = "v1"
	liveEndpointTemplate  = "wss://" + LiveAPIHost + "/%s/realtime"

	// MaxLiveModels caps how many fallback OpenAI Realtime models may be configured.
	MaxLiveModels = 8
	// MaxLiveModelIDLength matches contract.MaxWorkerModelNameRunes so every
	// configured OpenAI model ID fits stored transcript metadata.
	MaxLiveModelIDLength = 128
)

// AllowedLiveAPIVersions lists the allowlisted OpenAI Realtime API versions on
// LiveAPIHost. Arbitrary hosts or paths are never accepted.
var AllowedLiveAPIVersions = []string{"v1"}

// ErrInvalidLiveConfig is wrapped by configuration validation errors.
var ErrInvalidLiveConfig = errors.New("openai realtime: invalid configuration")

// ValidLiveAPIVersion reports whether version is in AllowedLiveAPIVersions.
func ValidLiveAPIVersion(version string) bool {
	return slices.Contains(AllowedLiveAPIVersions, version)
}

// LiveURLForVersion builds the OpenAI Realtime WebSocket URL on the fixed trusted
// OpenAI host for an allowlisted API version. An empty version selects
// DefaultLiveAPIVersion (matching DefaultLiveURL).
func LiveURLForVersion(version string) (string, error) {
	v := strings.TrimSpace(version)
	if v == "" {
		v = DefaultLiveAPIVersion
	}
	if !ValidLiveAPIVersion(v) {
		return "", fmt.Errorf("%w: unsupported API version (allowed: %s)", ErrInvalidLiveConfig, strings.Join(AllowedLiveAPIVersions, ", "))
	}
	return fmt.Sprintf(liveEndpointTemplate, v), nil
}

// NormalizeLiveAPIVersion validates and returns the canonical API version,
// defaulting empty input to DefaultLiveAPIVersion.
func NormalizeLiveAPIVersion(version string) (string, error) {
	v := strings.TrimSpace(version)
	if v == "" {
		return DefaultLiveAPIVersion, nil
	}
	if !ValidLiveAPIVersion(v) {
		return "", fmt.Errorf("%w: unsupported API version (allowed: %s)", ErrInvalidLiveConfig, strings.Join(AllowedLiveAPIVersions, ", "))
	}
	return v, nil
}

// ValidLiveModelID reports whether id is a safe bare OpenAI model identifier
// (without a "models/" prefix): 1..128 ASCII chars, starting with a lowercase
// letter, ending with a lowercase letter or digit, containing only [a-z0-9._-],
// and never containing "..".
func ValidLiveModelID(id string) bool {
	if len(id) == 0 || len(id) > MaxLiveModelIDLength {
		return false
	}
	first := id[0]
	if first < 'a' || first > 'z' {
		return false
	}
	last := id[len(id)-1]
	if !((last >= 'a' && last <= 'z') || (last >= '0' && last <= '9')) {
		return false
	}
	prevDot := false
	for i := 0; i < len(id); i++ {
		c := id[i]
		switch {
		case c >= 'a' && c <= 'z', c >= '0' && c <= '9', c == '-', c == '_':
			prevDot = false
		case c == '.':
			if prevDot {
				return false
			}
			prevDot = true
		default:
			return false
		}
	}
	return true
}

// ValidateLiveModels validates an explicit list of OpenAI Realtime model IDs. An
// empty slice is valid and means DefaultModels will be used.
func ValidateLiveModels(models []string) error {
	if len(models) == 0 {
		return nil
	}
	if len(models) > MaxLiveModels {
		return fmt.Errorf("%w: too many models (max %d)", ErrInvalidLiveConfig, MaxLiveModels)
	}
	seen := make(map[string]bool, len(models))
	for _, m := range models {
		if !ValidLiveModelID(m) {
			return fmt.Errorf("%w: invalid model id", ErrInvalidLiveConfig)
		}
		if seen[m] {
			return fmt.Errorf("%w: duplicate model id", ErrInvalidLiveConfig)
		}
		seen[m] = true
	}
	return nil
}

// ParseLiveModels parses a comma-separated list of safe OpenAI Realtime model IDs.
// Empty/whitespace-only input returns (nil, nil), preserving DefaultModels.
// Empty items (such as trailing commas), duplicates, invalid IDs, or more than
// MaxLiveModels items are rejected.
func ParseLiveModels(raw string) ([]string, error) {
	if strings.TrimSpace(raw) == "" {
		return nil, nil
	}
	parts := strings.Split(raw, ",")
	if len(parts) > MaxLiveModels {
		return nil, fmt.Errorf("%w: too many models (max %d)", ErrInvalidLiveConfig, MaxLiveModels)
	}
	out := make([]string, 0, len(parts))
	seen := make(map[string]bool, len(parts))
	for _, p := range parts {
		id := strings.TrimSpace(p)
		if id == "" {
			return nil, fmt.Errorf("%w: empty model id in list", ErrInvalidLiveConfig)
		}
		if !ValidLiveModelID(id) {
			return nil, fmt.Errorf("%w: invalid model id", ErrInvalidLiveConfig)
		}
		if seen[id] {
			return nil, fmt.Errorf("%w: duplicate model id", ErrInvalidLiveConfig)
		}
		seen[id] = true
		out = append(out, id)
	}
	return out, nil
}

// EffectiveModels returns a defensive copy of models when non-empty, otherwise
// a defensive copy of DefaultModels.
func EffectiveModels(models []string) []string {
	if len(models) == 0 {
		return slices.Clone(DefaultModels)
	}
	return slices.Clone(models)
}

// ReadOpenAIKey reads the same single-line key for calls, clips and rehearsals.
func ReadOpenAIKey(path string) (string, error) {
	raw, err := os.ReadFile(path)
	if err != nil {
		return "", err
	}
	key := strings.TrimSpace(string(raw))
	if key == "" || strings.ContainsAny(key, " \t\r\n") {
		return "", ErrMalformedKey
	}
	return key, nil
}

var ErrMalformedKey = errors.New("empty or malformed OpenAI key file")
