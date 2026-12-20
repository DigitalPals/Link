package main

import (
	"errors"
	"fmt"
	"strings"
	"time"

	"github.com/DigitalPals/link/server/callsvc/internal/receptionist"
)

const (
	openaiModelsFlag        = "openai-models"
	openaiModelsEnv         = "LINK_OPENAI_MODELS"
	openaiAPIVersionFlag    = "openai-api-version"
	openaiAPIVersionEnv     = "LINK_OPENAI_API_VERSION"
	openaiCheckIntervalFlag = "openai-check-interval"
	openaiCheckIntervalEnv  = "LINK_OPENAI_CHECK_INTERVAL"

	minOpenAICheckInterval = 30 * time.Second
	maxOpenAICheckInterval = time.Hour
)

var errOpenAIConfig = errors.New("invalid OpenAI configuration")

// openaiConfig is the validated OpenAI Realtime runtime configuration for
// link-callsvc. API version selection always stays on the fixed trusted OpenAI
// host (receptionist.LiveAPIHost).
type openaiConfig struct {
	Models        []string
	APIVersion    string
	LiveURL       string
	CheckInterval time.Duration // 0 means engine default
}

func defaultOpenAIConfig() openaiConfig {
	return openaiConfig{
		Models:     receptionist.EffectiveModels(nil),
		APIVersion: receptionist.DefaultLiveAPIVersion,
		LiveURL:    receptionist.DefaultLiveURL,
	}
}

// parseOpenAIConfig validates CLI/environment OpenAI settings, preserving
// built-in defaults for unset values.
func parseOpenAIConfig(rawModels, rawAPIVersion, rawCheckInterval string) (openaiConfig, error) {
	models, err := receptionist.ParseLiveModels(rawModels)
	if err != nil {
		return openaiConfig{}, fmt.Errorf("%w (--%s / %s): %w", errOpenAIConfig, openaiModelsFlag, openaiModelsEnv, err)
	}
	apiVersion, err := receptionist.NormalizeLiveAPIVersion(rawAPIVersion)
	if err != nil {
		return openaiConfig{}, fmt.Errorf("%w (--%s / %s): %w", errOpenAIConfig, openaiAPIVersionFlag, openaiAPIVersionEnv, err)
	}
	liveURL, err := receptionist.LiveURLForVersion(apiVersion)
	if err != nil {
		return openaiConfig{}, fmt.Errorf("%w (--%s / %s): %w", errOpenAIConfig, openaiAPIVersionFlag, openaiAPIVersionEnv, err)
	}
	var checkInterval time.Duration
	if s := strings.TrimSpace(rawCheckInterval); s != "" {
		d, err := time.ParseDuration(s)
		if err != nil || d < minOpenAICheckInterval || d > maxOpenAICheckInterval {
			return openaiConfig{}, fmt.Errorf("%w (--%s / %s): must be a duration from %s to %s",
				errOpenAIConfig, openaiCheckIntervalFlag, openaiCheckIntervalEnv, minOpenAICheckInterval, maxOpenAICheckInterval)
		}
		checkInterval = d
	}
	return openaiConfig{
		Models:        receptionist.EffectiveModels(models),
		APIVersion:    apiVersion,
		LiveURL:       liveURL,
		CheckInterval: checkInterval,
	}, nil
}
