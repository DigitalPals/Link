package main

import (
	"context"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"
	"unicode"
	"unicode/utf8"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

const (
	// maxVocabTerms and maxVocabTermRunes bound one call's spelling hints.
	maxVocabTerms     = contract.MaxVocabularyTerms
	maxVocabTermRunes = contract.MaxVocabularyTermRunes
	// maxHintPromptBytes keeps the prompt well inside Whisper's limit of
	// half its 448-token text context (about 224 tokens).
	maxHintPromptBytes = 480
)

// withVocabulary returns a copy of t that uses terms (names, places, company
// and product words) as spelling hints for one call. Only a whisperRunner
// uses hints; any other Transcriber comes back unchanged. The hints never go
// on a command line, into the environment or into a log: they steer the doubt
// marks, and with a whisper-cli that has --prompt-file (deploy/ai/bootstrap.sh)
// one decode reads them from a private file in the job's folder.
func withVocabulary(t Transcriber, terms []string) Transcriber {
	w, ok := t.(*whisperRunner)
	if !ok || w == nil {
		return t
	}
	c := *w
	c.vocab = sanitizeVocabulary(terms)
	c.prior = nil
	return &c
}

// withCallContext returns a copy of t that carries segments already transcribed
// on earlier tracks of the same call, so saved spellings that appeared on one
// side of the call are prioritized within the 480-byte prompt cap on the other.
// Like withVocabulary, it never mutates the shared transcriber or persists
// state past the current job.
func withCallContext(t Transcriber, prior []contract.WorkerSegment) Transcriber {
	w, ok := t.(*whisperRunner)
	if !ok || w == nil || len(prior) == 0 || len(w.vocab) == 0 {
		return t
	}
	c := *w
	c.prior = append([]contract.WorkerSegment(nil), prior...)
	return &c
}

// sanitizeVocabulary trims, cleans and de-duplicates hints (case-insensitive),
// keeping their order, at most maxVocabTerms of at most maxVocabTermRunes.
func sanitizeVocabulary(terms []string) []string {
	out := make([]string, 0, min(len(terms), maxVocabTerms))
	seen := make(map[string]bool)
	for _, term := range terms {
		if len(out) == maxVocabTerms {
			break
		}
		t := strings.Join(strings.FieldsFunc(strings.ToValidUTF8(term, ""), func(r rune) bool {
			return unicode.IsSpace(r) || unicode.IsControl(r) || r == unicode.ReplacementChar
		}), " ")
		// Commas separate hints in the prompt.
		t = strings.Trim(strings.ReplaceAll(t, ",", " "), " ")
		t = strings.Join(strings.Fields(t), " ")
		if utf8.RuneCountInString(t) > maxVocabTermRunes {
			t = truncateRunes(t, maxVocabTermRunes)
		}
		if !hasLetterOrDigit(t) {
			continue
		}
		k := strings.ToLower(t)
		if seen[k] {
			continue
		}
		seen[k] = true
		out = append(out, t)
	}
	if len(out) == 0 {
		return nil
	}
	return out
}

// promptFile returns an empty path for stock Whisper or missing hints.
// Its caller owns the containing private job folder and removes the file.
func (w *whisperRunner) promptFile(ctx context.Context, path string, segs []*speechSegment) string {
	prompt := hintPromptWithContext(w.vocab, segs, w.prior)
	if prompt == "" || !supportsPromptFile(ctx, w.BinPath, filepath.Dir(path)) {
		return ""
	}
	if err := writePrivateFile(path, []byte(prompt)); err != nil {
		return ""
	}
	return path
}

// hintPrompt builds the initial prompt for a decode from vocab (which arrives
// from Link oldest-first, newest at the end): hints resembling doubtful words
// in segs first, then remaining terms newest-first, packed into maxHintPromptBytes.
func hintPrompt(vocab []string, segs []*speechSegment) string {
	return hintPromptWithContext(vocab, segs, nil)
}

// hintPromptWithContext ranks saved spellings for one decode within the
// 480-byte prompt cap:
//  1. terms matching a doubtful word or hint in segs (targeted second listen);
//  2. terms matching distinctive words already heard on this call (segs or
//     earlier tracks in prior);
//  3. all remaining terms in reverse arrival order (most recently saved first,
//     since Link and both apps append newly saved spellings to the end).
func hintPromptWithContext(vocab []string, segs []*speechSegment, prior []contract.WorkerSegment) string {
	if len(vocab) == 0 {
		return ""
	}
	ordered := prioritizeVocabulary(vocab, segs, prior)
	var b strings.Builder
	for _, term := range ordered {
		add := len(term)
		if b.Len() > 0 {
			add += 2
		}
		if b.Len()+add+1 > maxHintPromptBytes {
			continue
		}
		if b.Len() > 0 {
			b.WriteString(", ")
		}
		b.WriteString(term)
	}
	if b.Len() == 0 {
		return ""
	}
	b.WriteString(".")
	return b.String()
}

type callContextWords struct {
	exact map[string]bool
	fuzzy []string // capitalized or uncertain distinctive words safe for sound/similarity match
}

func collectCallContext(segs []*speechSegment, prior []contract.WorkerSegment) (doubtHints map[string]bool, doubtFuzzy []string, ctx callContextWords) {
	doubtHints = make(map[string]bool)
	ctx.exact = make(map[string]bool)
	seenFuzzy := make(map[string]bool)
	seenDoubtFuzzy := make(map[string]bool)

	addContext := func(core string, allowFuzzy bool) {
		k := wordKey(core)
		if utf8.RuneCountInString(k) < 3 || hasDigit(k) || isHintStopword(k) {
			return
		}
		ctx.exact[k] = true
		if allowFuzzy && !seenFuzzy[k] {
			seenFuzzy[k] = true
			ctx.fuzzy = append(ctx.fuzzy, k)
		}
	}

	for _, seg := range segs {
		sentenceStart := true
		for _, w := range seg.Words {
			_, core, trail := splitWord(w.Text)
			if w.hint != "" {
				hk := wordKey(w.hint)
				if utf8.RuneCountInString(hk) >= 3 && !isHintStopword(hk) {
					doubtHints[hk] = true
				}
			}
			if core != "" {
				first, _ := utf8.DecodeRuneInString(core)
				allowFuzzy := (unicode.IsUpper(first) && !sentenceStart) || w.doubtful
				addContext(core, allowFuzzy)
				if w.doubtful && w.detail && !hasDigit(core) {
					k := wordKey(core)
					if utf8.RuneCountInString(k) >= 3 && !isHintStopword(k) && !seenDoubtFuzzy[k] {
						seenDoubtFuzzy[k] = true
						doubtFuzzy = append(doubtFuzzy, k)
					}
				}
			}
			sentenceStart = strings.ContainsAny(trail, ".?!")
		}
	}

	for _, seg := range prior {
		fields := strings.Fields(seg.Text)
		sentenceStart := true
		for i := 0; i < len(fields); i++ {
			f := fields[i]
			if f == doubtMark || f == "(?" {
				continue
			}
			// Unpack "(? Alternative)" written by Track 1's review so an
			// offered saved spelling immediately promotes that term on Track 2.
			inAlt := i > 0 && fields[i-1] == "(?"
			_, core, trail := splitWord(f)
			if core != "" {
				first, _ := utf8.DecodeRuneInString(core)
				markedNext := i+1 < len(fields) && (fields[i+1] == doubtMark || fields[i+1] == "(?")
				allowFuzzy := inAlt || markedNext || (unicode.IsUpper(first) && !sentenceStart)
				addContext(core, allowFuzzy)
			}
			if !inAlt {
				sentenceStart = strings.ContainsAny(trail, ".?!")
			}
		}
	}
	return doubtHints, doubtFuzzy, ctx
}

// termMatchKeys returns distinctive word keys (>= 3 letters, non-stopword) for
// a saved spelling, including hyphen-split parts (e.g. "Pieter-Jan" ->
// "pieterjan", "pieter", "jan") so split transcriptions still match.
func termMatchKeys(term string) []string {
	var keys []string
	seen := make(map[string]bool)
	add := func(s string) {
		k := wordKey(s)
		if utf8.RuneCountInString(k) < 3 || hasDigit(k) || isHintStopword(k) || seen[k] {
			return
		}
		seen[k] = true
		keys = append(keys, k)
	}
	for _, f := range strings.Fields(term) {
		_, core, _ := splitWord(f)
		add(core)
		if strings.ContainsRune(core, '-') {
			for _, part := range strings.Split(core, "-") {
				add(part)
			}
		}
	}
	return keys
}

func keyMatchesFuzzy(termKey string, fuzzy []string) bool {
	if len(fuzzy) == 0 {
		return false
	}
	tSound := dutchSoundKey(termKey)
	tLen := utf8.RuneCountInString(termKey)
	for _, fk := range fuzzy {
		if fk == termKey || dutchSoundKey(fk) == tSound {
			return true
		}
		fLen := utf8.RuneCountInString(fk)
		if float64(min(tLen, fLen)) >= hintSimilarity*float64(max(tLen, fLen)) && similarity(termKey, fk) >= hintSimilarity {
			return true
		}
	}
	return false
}

func prioritizeVocabulary(vocab []string, segs []*speechSegment, prior []contract.WorkerSegment) []string {
	doubtHints, doubtFuzzy, ctx := collectCallContext(segs, prior)
	type scoredTerm struct {
		term        string
		tier        int
		doubtHits   int
		contextHits int
		recency     int // original index in vocab: larger = saved more recently
	}
	items := make([]scoredTerm, 0, len(vocab))
	for i, term := range vocab {
		// A stored number is never evidence for a new price, time or ID.
		if hasDigit(term) {
			continue
		}
		dHits, cHits := 0, 0
		for _, k := range termMatchKeys(term) {
			if doubtHints[k] || keyMatchesFuzzy(k, doubtFuzzy) {
				dHits++
			}
			if ctx.exact[k] || keyMatchesFuzzy(k, ctx.fuzzy) {
				cHits++
			}
		}
		tier := 1
		if dHits > 0 {
			tier = 3
		} else if cHits > 0 {
			tier = 2
		}
		items = append(items, scoredTerm{
			term:        term,
			tier:        tier,
			doubtHits:   dHits,
			contextHits: cHits,
			recency:     i,
		})
	}
	sort.SliceStable(items, func(a, b int) bool {
		if items[a].tier != items[b].tier {
			return items[a].tier > items[b].tier
		}
		if items[a].doubtHits != items[b].doubtHits {
			return items[a].doubtHits > items[b].doubtHits
		}
		if items[a].contextHits != items[b].contextHits {
			return items[a].contextHits > items[b].contextHits
		}
		return items[a].recency > items[b].recency
	})
	ordered := make([]string, len(items))
	for i, it := range items {
		ordered[i] = it.term
	}
	return ordered
}

// writePrivateFile writes data to path readable by the worker only.
func writePrivateFile(path string, data []byte) error {
	f, err := os.OpenFile(path, os.O_WRONLY|os.O_CREATE|os.O_TRUNC|os.O_EXCL, 0o600)
	if err != nil {
		return err
	}
	if _, err := f.Write(data); err != nil {
		_ = f.Close()
		return err
	}
	return f.Close()
}

// promptFileProbe remembers, per whisper-cli binary, whether it understands
// --prompt-file. The stock v1.9.6 build does not.
var promptFileProbe struct {
	sync.Mutex
	known map[string]bool
}

// supportsPromptFile asks whisper-cli --help (once per binary version) whether
// it reads --prompt-file. It runs in dir, so a stray output file lands in the
// private job folder.
func supportsPromptFile(ctx context.Context, bin, dir string) bool {
	info, err := os.Stat(bin)
	if err != nil {
		return false
	}
	key := fmt.Sprintf("%s|%d|%d", bin, info.Size(), info.ModTime().UnixNano())
	promptFileProbe.Lock()
	defer promptFileProbe.Unlock()
	if v, ok := promptFileProbe.known[key]; ok {
		return v
	}
	probeCtx, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	cmd := exec.CommandContext(probeCtx, bin, "--help")
	cmd.Dir = dir
	var out cappedBuffer
	out.max = 64 << 10
	cmd.Stdout = &out
	cmd.Stderr = &out
	configureSubprocess(cmd)
	_ = cmd.Run() // --help exits 0, but only the text matters
	if probeCtx.Err() != nil {
		return false // unknown: ask again next time
	}
	v := strings.Contains(out.String(), "--prompt-file")
	if promptFileProbe.known == nil {
		promptFileProbe.known = make(map[string]bool)
	}
	promptFileProbe.known[key] = v
	return v
}
