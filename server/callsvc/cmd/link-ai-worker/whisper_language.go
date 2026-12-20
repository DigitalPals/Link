package main

import (
	"regexp"
	"strconv"
	"strings"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

// autoKeepConfidence: with --language auto, Whisper's guess of a language
// other than Dutch is kept only when it is at least this sure. Below it the
// track is decoded again as Dutch: most of the owner's calls are Dutch, and on a
// narrow phone line Whisper often mistakes short Dutch phrases for Afrikaans,
// German or English.
const (
	autoKeepConfidence      = 0.85
	afrikaansKeepConfidence = 0.97
)

// detectedLanguageLine matches whisper.cpp's log line
// "whisper_full_with_state: auto-detected language: nl (p = 0.981234)".
var detectedLanguageLine = regexp.MustCompile(`auto-detected language: ([a-z]{2,3}) \(p = ([0-9.eE+-]+)\)`)

// parseDetectedLanguage reads the language Whisper detected, and how sure it
// was, from its captured log (never logged itself).
func parseDetectedLanguage(stderr string) (lang string, p float64, ok bool) {
	m := detectedLanguageLine.FindStringSubmatch(stderr)
	if m == nil {
		return "", 0, false
	}
	p, err := strconv.ParseFloat(m[2], 64)
	if err != nil || p != p || p < 0 || p > 1 {
		return "", 0, false
	}
	lang = strings.ToLower(m[1])
	if !contract.ValidWorkerLanguage(lang) {
		return "", 0, false
	}
	return lang, p, true
}

// dutchFirstRerun reports whether an "auto" pass must be decoded again as
// Dutch: when Whisper didn't say which language it heard, or heard another
// language without being sure of it. Afrikaans needs near certainty
// (afrikaansKeepConfidence): it shares most words with Dutch, and Whisper's
// guess between them on phone audio is weak evidence.
func dutchFirstRerun(lang string, p float64, ok bool) bool {
	switch {
	case !ok:
		return true
	case lang == "nl":
		return false
	case lang == "af":
		return p < afrikaansKeepConfidence
	default:
		return p < autoKeepConfidence
	}
}
