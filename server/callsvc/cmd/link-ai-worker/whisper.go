package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"syscall"
	"time"
	"unicode"
	"unicode/utf8"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

// Transcriber turns one recorded WAV track into timestamped segments.
type Transcriber interface {
	Transcribe(ctx context.Context, track contract.WorkerTrack, wavPath, jobDir string) (TrackTranscript, error)
	ModelName() string
}

// TrackTranscript is the cleaned output of transcribing one side of a call.
type TrackTranscript struct {
	Language string
	Segments []contract.WorkerSegment
}

// whisperRunner invokes whisper.cpp's whisper-cli on the AI guest (Vulkan + Silero VAD).
// docs/dutch-speech.md explains the Dutch-first passes it runs per track.
type whisperRunner struct {
	BinPath   string
	ModelPath string
	VADModel  string
	Language  string // "nl" by default, or "auto" (Dutch first)
	Threads   int
	BeamSize  int
	Timeout   time.Duration

	// vocab holds the call's spelling hints (withVocabulary). They never go
	// on argv, into the environment or into a log.
	vocab []string
	// prior holds segments already transcribed on earlier tracks of the same
	// call (withCallContext), used only to prioritize relevant saved spellings
	// within the 480-byte prompt cap and when breaking hint ties.
	prior []contract.WorkerSegment
}

func (w *whisperRunner) ModelName() string {
	return sttModelLabel(w.ModelPath)
}

func sttModelLabel(modelPath string) string {
	base := filepath.Base(modelPath)
	base = strings.TrimSuffix(base, filepath.Ext(base))
	if strings.HasPrefix(base, "ggml-") {
		base = "whisper-" + strings.TrimPrefix(base, "ggml-")
	}
	base = sanitizeModelLabel(base)
	if base == "" {
		return "whisper"
	}
	return base
}

func llmModelLabel(modelPath string) string {
	base := filepath.Base(modelPath)
	base = strings.TrimSuffix(base, filepath.Ext(base))
	base = sanitizeModelLabel(base)
	if base == "" {
		return "llama"
	}
	return base
}

func sanitizeModelLabel(s string) string {
	var b strings.Builder
	for _, r := range s {
		if unicode.IsControl(r) || r == unicode.ReplacementChar {
			continue
		}
		if utf8.RuneCountInString(b.String()) >= contract.MaxWorkerModelNameRunes {
			break
		}
		b.WriteRune(r)
	}
	return strings.TrimSpace(b.String())
}

type whisperPass struct {
	language string
	// quiet passes -np. The auto pass leaves whisper.cpp's log on, because
	// the detected language's probability is only in that log.
	quiet      bool
	promptFile string
}

func (w *whisperRunner) configuredLanguage() string {
	lang := strings.ToLower(strings.TrimSpace(w.Language))
	if lang == "" {
		lang = "nl"
	}
	return lang
}

func (w *whisperRunner) threads() int {
	if w.Threads <= 0 {
		return 8
	}
	return w.Threads
}

func (w *whisperRunner) beam() int {
	if w.BeamSize <= 0 {
		return 5
	}
	return w.BeamSize
}

// passArgs returns the whisper-cli flags for one pass over a whole track.
// Vulkan GPU is on by default in whisper-cli (no --no-gpu), with Silero VAD
// and full JSON output (per-token probabilities for the doubt marks).
func (w *whisperRunner) passArgs(p whisperPass, wavPath, outPrefix string) []string {
	args := []string{
		"-m", w.ModelPath,
		"-f", wavPath,
		"-l", p.language,
		"-t", strconv.Itoa(w.threads()),
		"-bs", strconv.Itoa(w.beam()),
		"-ojf",
		"-of", outPrefix,
	}
	if p.promptFile != "" {
		args = append(args, "--prompt-file", p.promptFile)
	}
	if p.quiet {
		args = append(args, "-np")
	}
	if strings.TrimSpace(w.VADModel) != "" {
		// In the Dutch phone benchmark, longer padding and minimum
		// silence lost dates. Keep the pinned Silero defaults.
		args = append(args, "--vad", "-vm", w.VADModel)
	}
	return args
}

func (w *whisperRunner) Transcribe(ctx context.Context, track contract.WorkerTrack, wavPath, jobDir string) (TrackTranscript, error) {
	runCtx := ctx
	var cancel context.CancelFunc
	if w.Timeout > 0 {
		runCtx, cancel = context.WithTimeout(ctx, w.Timeout)
		defer cancel()
	}
	outPrefix := filepath.Join(jobDir, "whisper-"+string(track))

	// Pass 1: the whole track. "auto" lets Whisper detect the language, and
	// keeps it only when it is Dutch or clearly something else.
	lang := w.configuredLanguage()
	pass := whisperPass{language: lang, quiet: lang != "auto"}
	// A saved name helps during decoding, before Whisper commits to a
	// different spelling. Only prompt whole tracks with voice detection
	// enabled. Without it Whisper can repeat the names over silence.
	if strings.TrimSpace(w.VADModel) != "" && (lang == "nl" || lang == "auto") {
		pass.promptFile = w.promptFile(runCtx, outPrefix+"-hints.txt", nil)
		if pass.promptFile != "" {
			defer os.Remove(pass.promptFile)
		}
	}
	started := time.Now()
	doc, stderr, err := w.runPass(runCtx, pass, wavPath, outPrefix)
	if err != nil && pass.promptFile != "" && runCtx.Err() == nil {
		// A broken optional CLI feature must not cost the call. Use a
		// different output path so a partial file is never mistaken for a result.
		pass.promptFile = ""
		doc, stderr, err = w.runPass(runCtx, pass, wavPath, outPrefix+"-plain")
	}
	if ctx.Err() != nil {
		return TrackTranscript{}, ctx.Err()
	}
	if err != nil {
		return TrackTranscript{}, err
	}
	if lang == "auto" {
		detected, p, ok := parseDetectedLanguage(stderr)
		if rerun := dutchFirstRerun(detected, p, ok); rerun && fitsBudget(runCtx, time.Since(started)) {
			// Pass 1b: a doubtful guess (or "af" for Dutch phone audio) is
			// decoded again as Dutch. If that fails, the first result stays.
			nlDoc, _, nlErr := w.runPass(runCtx, whisperPass{language: "nl", quiet: true, promptFile: pass.promptFile}, wavPath, outPrefix+"-nl")
			if ctx.Err() != nil {
				return TrackTranscript{}, ctx.Err()
			}
			if nlErr == nil {
				// A truncated optional rerun must never destroy the first pass.
				if nlSegs, _, parseErr := decodeWhisperDoc(nlDoc, "nl"); parseErr == nil && len(nlSegs) > 0 {
					doc = nlDoc
				}
			}
		}
	}

	segs, docLang, err := decodeWhisperDoc(doc, w.Language)
	if err != nil {
		return TrackTranscript{}, newJobError(contract.WorkerFailTranscribeFailed, "parse whisper json", err)
	}

	// Pass 2: decode the moments with doubtful names, numbers and hinted
	// words once more on their own. It only ever adds or removes doubt marks.
	reviewWordsWithContext(segs, w.vocab, w.prior, docLang)
	if needsSecondLook(segs) {
		// Do not confirm a guess by giving both decodes the same names.
		check := *w
		if pass.promptFile != "" {
			check.vocab = nil
			check.prior = nil
		}
		check.secondLook(runCtx, track, wavPath, jobDir, docLang, segs)
		if ctx.Err() != nil {
			return TrackTranscript{}, ctx.Err()
		}
	}
	return TrackTranscript{Language: docLang, Segments: renderSegments(segs, track)}, nil
}

// runPass runs whisper-cli once and returns its JSON output and its captured
// stderr (kept in memory only: it can echo recognized speech).
func (w *whisperRunner) runPass(ctx context.Context, p whisperPass, wavPath, outPrefix string) ([]byte, string, error) {
	jsonPath := outPrefix + ".json"
	cmd := exec.CommandContext(ctx, w.BinPath, w.passArgs(p, wavPath, outPrefix)...)
	cmd.Stdin = nil
	// Keep stdout/stderr bounded in memory and NEVER log their contents (they
	// can echo recognized speech). Only inspect stderr to classify GPU errors
	// and to read the detected language.
	var stdout, stderr cappedBuffer
	stdout.max = 64 << 10
	stderr.max = 256 << 10
	cmd.Stdout = &stdout
	cmd.Stderr = &stderr
	configureSubprocess(cmd)

	err := cmd.Run()
	if ctx.Err() != nil && err != nil {
		if errors.Is(ctx.Err(), context.DeadlineExceeded) {
			return nil, "", newJobError(contract.WorkerFailTranscribeFailed, "whisper-cli", errors.New("timed out"))
		}
		return nil, "", ctx.Err()
	}
	if err != nil {
		reason := classifySubprocessFailure(stderr.String(), contract.WorkerFailTranscribeFailed)
		return nil, "", newJobError(reason, "whisper-cli", exitErrorSummary(err))
	}
	raw, err := os.ReadFile(jsonPath)
	if err != nil {
		reason := classifySubprocessFailure(stderr.String(), contract.WorkerFailTranscribeFailed)
		return nil, "", newJobError(reason, "read whisper json", errors.New("whisper output missing"))
	}
	// Tighten permissions on the generated JSON inside the private work dir.
	_ = os.Chmod(jsonPath, 0o600)
	return raw, stderr.String(), nil
}

// fitsBudget reports whether another run that takes about as long as the
// last one still fits before ctx's deadline, with half a minute to spare.
func fitsBudget(ctx context.Context, last time.Duration) bool {
	deadline, ok := ctx.Deadline()
	if !ok {
		return true
	}
	return time.Until(deadline) > last+30*time.Second
}

// whisperJSON matches whisper.cpp's -oj JSON schema.
type whisperJSON struct {
	Result struct {
		Language string `json:"language"`
	} `json:"result"`
	Transcription []struct {
		Offsets *struct {
			From int64 `json:"from"`
			To   int64 `json:"to"`
		} `json:"offsets"`
		Timestamps struct {
			From string `json:"from"`
			To   string `json:"to"`
		} `json:"timestamps"`
		Text   string `json:"text"`
		Tokens []struct {
			Text string  `json:"text"`
			P    float64 `json:"p"`
		} `json:"tokens"`
	} `json:"transcription"`
}

// parseWhisperJSON parses one whisper-cli JSON file into a track transcript,
// without doubt marks (no review).
func parseWhisperJSON(raw []byte, track contract.WorkerTrack, configuredLang string) (TrackTranscript, error) {
	segs, lang, err := decodeWhisperDoc(raw, configuredLang)
	if err != nil {
		return TrackTranscript{}, err
	}
	return TrackTranscript{Language: lang, Segments: renderSegments(segs, track)}, nil
}

// nonFiniteJSON matches the "nan" and "inf" that whisper-cli's -ojf can write
// for a token's probability or DTW time; JSON has no such numbers.
var nonFiniteJSON = regexp.MustCompile(`("(?:p|t_dtw)":\s*)-?(?:nan|inf)[a-z()]*`)

// decodeWhisperDoc parses whisper-cli's JSON into segments with their words
// (when -ojf wrote tokens) and the language tag.
func decodeWhisperDoc(raw []byte, configuredLang string) ([]*speechSegment, string, error) {
	var doc whisperJSON
	if err := json.Unmarshal(raw, &doc); err != nil {
		if err := json.Unmarshal(nonFiniteJSON.ReplaceAll(raw, []byte("${1}0")), &doc); err != nil {
			return nil, "", errors.New("malformed whisper json")
		}
	}

	lang := strings.ToLower(strings.TrimSpace(doc.Result.Language))
	if !contract.ValidWorkerLanguage(lang) {
		cfg := strings.ToLower(strings.TrimSpace(configuredLang))
		if contract.ValidWorkerLanguage(cfg) {
			lang = cfg
		} else {
			lang = ""
		}
	}

	segs := make([]*speechSegment, 0, len(doc.Transcription))
	for _, item := range doc.Transcription {
		text := cleanSegmentText(item.Text)
		if text == "" || isSubtitleCredit(text) {
			continue
		}
		var startMS, endMS int64
		if item.Offsets != nil {
			startMS = item.Offsets.From
			endMS = item.Offsets.To
		} else {
			var err error
			startMS, err = parseWhisperTimestamp(item.Timestamps.From)
			if err != nil {
				return nil, "", errors.New("invalid start timestamp")
			}
			endMS, err = parseWhisperTimestamp(item.Timestamps.To)
			if err != nil {
				return nil, "", errors.New("invalid end timestamp")
			}
		}
		if startMS < 0 {
			startMS = 0
		}
		// No recording runs past the cap, but Whisper's times can overshoot
		// its end a little: keep every segment inside it, or the whole
		// result fails validation.
		if startMS > contract.MaxTranscriptOffsetMS {
			continue
		}
		if endMS > contract.MaxTranscriptOffsetMS {
			endMS = contract.MaxTranscriptOffsetMS
		}
		if endMS < startMS {
			endMS = startMS
		}
		toks := make([]whisperToken, 0, len(item.Tokens))
		for _, t := range item.Tokens {
			toks = append(toks, whisperToken{Text: t.Text, P: t.P})
		}
		// Never drop a word or change a spelling just because token
		// boundaries or the decoder's token list differ from its text.
		words := wordsFromTokens(toks)
		if words != nil && markedText(words) != text {
			words = nil
		}
		segs = append(segs, &speechSegment{
			StartMS: startMS,
			EndMS:   endMS,
			Text:    text,
			Words:   words,
		})
	}
	return segs, lang, nil
}

// parseWhisperTimestamp parses "HH:MM:SS,mmm" or "HH:MM:SS.mmm" to milliseconds.
func parseWhisperTimestamp(s string) (int64, error) {
	s = strings.TrimSpace(s)
	s = strings.ReplaceAll(s, ",", ".")
	parts := strings.Split(s, ":")
	if len(parts) != 3 {
		return 0, errors.New("bad timestamp")
	}
	h, err := strconv.ParseInt(parts[0], 10, 64)
	if err != nil || h < 0 {
		return 0, errors.New("bad hours")
	}
	m, err := strconv.ParseInt(parts[1], 10, 64)
	if err != nil || m < 0 || m >= 60 {
		return 0, errors.New("bad minutes")
	}
	secParts := strings.Split(parts[2], ".")
	if len(secParts) > 2 {
		return 0, errors.New("bad seconds")
	}
	sec, err := strconv.ParseInt(secParts[0], 10, 64)
	if err != nil || sec < 0 || sec >= 60 {
		return 0, errors.New("bad seconds")
	}
	var ms int64
	if len(secParts) == 2 && secParts[1] != "" {
		frac := secParts[1]
		if len(frac) > 3 {
			frac = frac[:3]
		}
		for len(frac) < 3 {
			frac += "0"
		}
		ms, err = strconv.ParseInt(frac, 10, 64)
		if err != nil || ms < 0 {
			return 0, errors.New("bad milliseconds")
		}
	}
	return ((h*60+m)*60+sec)*1000 + ms, nil
}

// cleanSegmentText normalizes whitespace, strips control characters and drops
// whisper non-speech placeholders like [BLANK_AUDIO].
func cleanSegmentText(s string) string {
	if !utf8.ValidString(s) {
		s = strings.ToValidUTF8(s, "")
	}
	var b strings.Builder
	prevSpace := true
	for _, r := range s {
		if r == unicode.ReplacementChar {
			continue
		}
		if unicode.IsSpace(r) || unicode.IsControl(r) {
			if !prevSpace {
				b.WriteByte(' ')
				prevSpace = true
			}
			continue
		}
		b.WriteRune(r)
		prevSpace = false
	}
	out := strings.TrimSpace(b.String())
	switch strings.ToUpper(out) {
	case "",
		"[BLANK_AUDIO]", "(BLANK_AUDIO)",
		"[SILENCE]", "(SILENCE)", "[STILTE]", "(STILTE)",
		"[MUSIC]", "(MUSIC)", "[MUZIEK]", "(MUZIEK)",
		"[NOISE]", "(NOISE)", "[RUIS]", "(RUIS)",
		"[LAUGHTER]", "(LAUGHTER)", "[GELACH]", "(GELACH)",
		"[APPLAUSE]", "(APPLAUSE)", "[APPLAUS]", "(APPLAUS)",
		"♪", "♫", "[♪]", "(♪)":
		return ""
	}
	if utf8.RuneCountInString(out) > contract.MaxWorkerSegmentTextRunes {
		out = truncateRunes(out, contract.MaxWorkerSegmentTextRunes)
	}
	return out
}

func truncateRunes(s string, maxRunes int) string {
	if maxRunes <= 0 {
		return ""
	}
	count := 0
	for i := range s {
		if count == maxRunes {
			return strings.TrimSpace(s[:i])
		}
		count++
	}
	return s
}

// mergeTrackTranscripts merges per-track segments into one chronologically
// sorted slice and picks the call's canonical language tag.
func mergeTrackTranscripts(tracks []TrackTranscript, configuredLang string) (language string, merged []contract.WorkerSegment) {
	merged = make([]contract.WorkerSegment, 0)
	langWeight := make(map[string]int)
	for _, tr := range tracks {
		weight := 0
		for _, seg := range tr.Segments {
			merged = append(merged, seg)
			weight += utf8.RuneCountInString(seg.Text)
		}
		if contract.ValidWorkerLanguage(tr.Language) {
			if weight == 0 {
				weight = 1
			}
			langWeight[tr.Language] += weight
		}
	}

	sort.SliceStable(merged, func(i, j int) bool {
		if merged[i].StartMS != merged[j].StartMS {
			return merged[i].StartMS < merged[j].StartMS
		}
		if merged[i].EndMS != merged[j].EndMS {
			return merged[i].EndMS < merged[j].EndMS
		}
		return trackSortOrder(merged[i].Track) < trackSortOrder(merged[j].Track)
	})

	if len(merged) > contract.MaxWorkerSegments {
		merged = merged[:contract.MaxWorkerSegments]
	}

	cfg := strings.ToLower(strings.TrimSpace(configuredLang))
	if cfg != "" && cfg != "auto" && contract.ValidWorkerLanguage(cfg) {
		language = cfg
		return language, merged
	}
	bestLang := ""
	bestWeight := -1
	for lang, w := range langWeight {
		if w > bestWeight || (w == bestWeight && lang < bestLang) {
			bestLang = lang
			bestWeight = w
		}
	}
	if bestLang != "" {
		return bestLang, merged
	}
	return "nl", merged
}

func trackSortOrder(t contract.WorkerTrack) int {
	if t == contract.WorkerTrackRemote {
		return 0
	}
	return 1
}

// configureSubprocess puts child tools in their own process group so timeout or
// SIGTERM cleanly terminates the entire group.
func configureSubprocess(cmd *exec.Cmd) {
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	cmd.Cancel = func() error {
		if cmd.Process == nil {
			return nil
		}
		return syscall.Kill(-cmd.Process.Pid, syscall.SIGTERM)
	}
	cmd.WaitDelay = 5 * time.Second
}

// classifySubprocessFailure checks captured stderr (never logged) for known
// Vulkan / GPU / memory allocation failures.
func classifySubprocessFailure(stderr string, fallback contract.WorkerFailReason) contract.WorkerFailReason {
	lower := strings.ToLower(stderr)
	gpuIndicators := []string{
		"outofdevicememory",
		"erroroutofdevicememory",
		"vk::outofdevicememory",
		"ggml_vulkan: failed",
		"no vulkan",
		"vulkan device not found",
		"failed to allocate",
		"cannot allocate memory",
		"/dev/dri/render",
		"device lost",
		"vk_error_device_lost",
	}
	for _, needle := range gpuIndicators {
		if strings.Contains(lower, needle) {
			return contract.WorkerFailGPUUnavailable
		}
	}
	return fallback
}

// exitErrorSummary returns a privacy-safe error description containing only
// the process exit code or timeout status (never command output).
func exitErrorSummary(err error) error {
	if err == nil {
		return nil
	}
	if errors.Is(err, context.DeadlineExceeded) {
		return errors.New("timed out")
	}
	var ee *exec.ExitError
	if errors.As(err, &ee) {
		return fmt.Errorf("exited with status %d", ee.ExitCode())
	}
	var pe *os.PathError
	if errors.As(err, &pe) {
		return fmt.Errorf("%s failed: %v", pe.Op, pe.Err)
	}
	return errors.New("process failed")
}

// cappedBuffer collects up to max bytes and silently discards the rest.
type cappedBuffer struct {
	buf bytes.Buffer
	max int
}

func (c *cappedBuffer) Write(p []byte) (int, error) {
	if c.max <= 0 {
		return len(p), nil
	}
	rem := c.max - c.buf.Len()
	if rem > 0 {
		if len(p) > rem {
			_, _ = c.buf.Write(p[:rem])
		} else {
			_, _ = c.buf.Write(p)
		}
	}
	return len(p), nil
}

func (c *cappedBuffer) String() string { return c.buf.String() }
