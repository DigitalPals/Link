package main

import (
	"context"
	"encoding/binary"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

func tok(text string, p float64) whisperToken { return whisperToken{Text: text, P: p} }

func reviewed(vocab []string, tokens ...whisperToken) *speechSegment {
	seg := &speechSegment{StartMS: 1000, EndMS: 3000, Words: wordsFromTokens(tokens)}
	reviewWords([]*speechSegment{seg}, vocab)
	return seg
}

func TestWordsFromTokensJoinsSubwordsAndSkipsSpecialTokens(t *testing.T) {
	words := wordsFromTokens([]whisperToken{
		tok("[_BEG_]", 1), tok(" Met", 0.99), tok(" Jan", 0.3), tok("ssen", 0.9), tok(",", 0.01),
		tok(" 06", 0.8), tok("-", 0.1), tok("12", 0.7), tok("[_TT_150]", 1), tok("<|nl|>", 1),
	})
	if len(words) != 3 {
		t.Fatalf("words = %d, want 3", len(words))
	}
	if words[1].Text != "Janssen," || words[1].P != 0.3 {
		t.Fatalf("word 1 = %q p=%v, want Janssen, p=0.3 (punctuation must not lower it)", words[1].Text, words[1].P)
	}
	if words[2].Text != "06-12" || words[2].P != 0.7 {
		t.Fatalf("word 2 = %q p=%v", words[2].Text, words[2].P)
	}
}

func TestReviewMarksDoubtfulDetailsOnly(t *testing.T) {
	seg := reviewed(nil,
		tok(" Goedemiddag", 0.40), tok(",", 0.9), // sentence start, not a detail, above wordDoubtP
		tok(" met", 0.99), tok(" Pieter", 0.45), tok("sen", 0.9), // name mid-sentence, unsure
		tok(" van", 0.99), tok(" Acme", 0.95), // name, sure
		tok(" over", 0.98), tok(" order", 0.97), tok(" 47", 0.5), tok("11", 0.9), tok(".", 0.9),
		tok(" Ver", 0.1), tok("zekering", 0.9), // plain word, very unsure
		tok(" is", 0.2), // short plain word: left alone
	)
	got := markedText(seg.Words)
	want := "Goedemiddag, met Pietersen (?) van Acme over order 4711 (?). Verzekering (?) is"
	if got != want {
		t.Fatalf("marked =\n %q\nwant\n %q", got, want)
	}
	if !needsSecondLook([]*speechSegment{seg}) {
		t.Fatal("doubtful name and number must ask for a second look")
	}
}

func TestReviewUsesSpellingHintsWithoutReplacing(t *testing.T) {
	vocab := sanitizeVocabulary([]string{"Jansen", "Bakkerij de Vries"})
	seg := reviewed(vocab,
		tok(" Met", 0.99), tok(" Janssen", 0.97), tok(" van", 0.99), tok(" bakkerij", 0.95),
		tok(" de", 0.99), tok(" Vries", 0.4), tok(".", 0.9),
	)
	got := markedText(seg.Words)
	// Janssen is heard surely but resembles the hint: kept, with the hint as
	// the other spelling. Vries is exactly a hinted word: no mark.
	want := "Met Janssen (? Jansen) van bakkerij de Vries."
	if got != want {
		t.Fatalf("marked = %q, want %q", got, want)
	}
}

func TestSecondLookConfirmsOrOffersAnotherReading(t *testing.T) {
	seg := reviewed(nil,
		tok(" Met", 0.99), tok(" Pieter", 0.3), tok("sen", 0.9), tok(",", 0.9),
		tok(" order", 0.97), tok(" 47", 0.4), tok("11", 0.9), tok(" van", 0.99), tok(" Smit", 0.5), tok(".", 0.9),
	)
	again := wordsFromTokens([]whisperToken{
		tok(" Met", 0.99), tok(" Peters", 0.8), tok("en", 0.9), tok(",", 0.9),
		tok(" order", 0.97), tok(" 47", 0.95), tok("11", 0.95), tok(" van", 0.99), tok(" Smid", 0.2), tok(".", 0.9),
	})
	applySecondLook([]*speechSegment{seg}, again)
	got := markedText(seg.Words)
	// 4711 heard surely twice: no mark. Pietersen/Petersen disagree: both
	// shown, nothing replaced. Smid is less sure than Smit: no alternative.
	want := "Met Pietersen (? Petersen), order 4711 van Smit (?)."
	if got != want {
		t.Fatalf("marked = %q, want %q", got, want)
	}
}

func TestDutchFirstAutoLanguage(t *testing.T) {
	for _, tc := range []struct {
		log   string
		rerun bool
	}{
		{"whisper_full_with_state: auto-detected language: nl (p = 0.412000)", false},
		{"whisper_full_with_state: auto-detected language: de (p = 0.612000)", true},
		{"whisper_full_with_state: auto-detected language: en (p = 0.950000)", false},
		{"whisper_full_with_state: auto-detected language: af (p = 0.900000)", true},
		{"whisper_full_with_state: auto-detected language: af (p = 0.990000)", false},
		{"no language line", true},
		{"auto-detected language: xx (p = 7.0)", true},
	} {
		lang, p, ok := parseDetectedLanguage(tc.log)
		if got := dutchFirstRerun(lang, p, ok); got != tc.rerun {
			t.Errorf("%q: rerun = %v, want %v", tc.log, got, tc.rerun)
		}
	}
}

func TestSanitizeVocabulary(t *testing.T) {
	terms := []string{"  Jansen ", "jansen", "De\tVries\x00", "A, B", "!!!", strings.Repeat("x", 100)}
	for i := 0; i < 200; i++ {
		terms = append(terms, "term"+strings.Repeat("y", i%5)+string(rune('a'+i%26))+string(rune('a'+i/26)))
	}
	got := sanitizeVocabulary(terms)
	if len(got) != maxVocabTerms {
		t.Fatalf("len = %d, want %d", len(got), maxVocabTerms)
	}
	if got[0] != "Jansen" || got[1] != "De Vries" || got[2] != "A B" {
		t.Fatalf("got %q", got[:4])
	}
	if len([]rune(got[3])) != maxVocabTermRunes {
		t.Fatalf("long term = %d runes", len([]rune(got[3])))
	}
	if sanitizeVocabulary(nil) != nil || sanitizeVocabulary([]string{" ", "--"}) != nil {
		t.Fatal("no usable terms must give nil")
	}
}

func TestHintPromptPutsResemblingHintsFirstAndFits(t *testing.T) {
	var vocab []string
	for i := 0; i < 100; i++ {
		vocab = append(vocab, "Naam"+string(rune('A'+i%26))+strings.Repeat("q", i%7))
	}
	vocab = append(vocab, "Jansen")
	seg := reviewed(vocab, tok(" Met", 0.9), tok(" Janssen", 0.9))
	p := hintPrompt(vocab, []*speechSegment{seg})
	if !strings.HasPrefix(p, "Jansen, ") || !strings.HasSuffix(p, ".") || len(p) > maxHintPromptBytes {
		t.Fatalf("prompt = %q (%d bytes)", p, len(p))
	}
	if hintPrompt(nil, nil) != "" {
		t.Fatal("no vocabulary, no prompt")
	}
}

func TestWithVocabularyReturnsAConfiguredCopy(t *testing.T) {
	orig := &whisperRunner{BinPath: "/x", Language: "nl"}
	got := withVocabulary(orig, []string{"Jansen"})
	w, ok := got.(*whisperRunner)
	if !ok || w == orig || len(w.vocab) != 1 || orig.vocab != nil || w.BinPath != "/x" {
		t.Fatalf("withVocabulary = %#v", got)
	}
	other := fakeTranscriber{}
	if withVocabulary(other, []string{"x"}) != Transcriber(other) {
		t.Fatal("other transcribers come back unchanged")
	}
}

type fakeTranscriber struct{}

func (fakeTranscriber) Transcribe(context.Context, contract.WorkerTrack, string, string) (TrackTranscript, error) {
	return TrackTranscript{}, nil
}
func (fakeTranscriber) ModelName() string { return "fake" }

func TestSubtitleCreditsAreDropped(t *testing.T) {
	for _, s := range []string{
		"Ondertiteling door TV Gelderland 2021",
		"Ondertitels ingediend door de Amara.org gemeenschap",
		"Subtitles by the Amara.org community",
		"Bedankt voor het kijken!",
		"Bedankt voor het kijken naar deze video.",
		"Vergeet niet te abonneren!",
		"Thank you for watching!",
		"Thanks for watching.",
	} {
		if !isSubtitleCredit(s) {
			t.Errorf("%q must be dropped", s)
		}
	}
	for _, s := range []string{
		"Wie deed de ondertiteling door de week?",
		"Bedankt voor het bellen.",
		"Heeft u naar de offerte gekeken?",
	} {
		if isSubtitleCredit(s) {
			t.Errorf("%q must be kept", s)
		}
	}
	for _, noise := range []string{"[MUZIEK]", "(Muziek)", "[RUIS]", "(Silence)", "[LAUGHTER]", "♪", "♫"} {
		if got := cleanSegmentText(noise); got != "" {
			t.Errorf("cleanSegmentText(%q) = %q, want empty", noise, got)
		}
	}
	if got := cleanSegmentText("Er staat muziek op de achtergrond."); got != "Er staat muziek op de achtergrond." {
		t.Errorf("cleanSegmentText dropped real speech: %q", got)
	}
}

func TestDecodeWhisperDocToleratesNonFiniteNumbers(t *testing.T) {
	raw := []byte(`{"result":{"language":"nl"},"transcription":[{"offsets":{"from":0,"to":900},"text":" Hallo","tokens":[{"text":" Hallo","p":nan,"t_dtw":-nan}]}]}`)
	segs, lang, err := decodeWhisperDoc(raw, "nl")
	if err != nil || lang != "nl" || len(segs) != 1 || len(segs[0].Words) != 1 || segs[0].Words[0].P != 0 {
		t.Fatalf("segs=%v lang=%q err=%v", segs, lang, err)
	}
}

func TestSecondLookWindowsMergeAndStayBounded(t *testing.T) {
	doubt := func(start, end int64) *speechSegment {
		s := &speechSegment{StartMS: start, EndMS: end, Words: []*speechWord{{Text: "Jansen", P: 0.1}}}
		s.Words[0].detail, s.Words[0].doubtful = true, true
		return s
	}
	plain := &speechSegment{StartMS: 5000, EndMS: 6000, Words: []*speechWord{{Text: "ja", P: 0.9}}}
	segs := []*speechSegment{doubt(1000, 2000), doubt(2400, 3000), plain, doubt(40000, 80000)}
	for i := 0; i < 30; i++ {
		segs = append(segs, doubt(int64(100000+i*10000), int64(102000+i*10000)))
	}
	wins := secondLookWindows(segs)
	if len(wins) != secondLookMaxWindows {
		t.Fatalf("windows = %d", len(wins))
	}
	if wins[0].StartMS != 700 || wins[0].EndMS != 3300 || len(wins[0].Segs) != 2 {
		t.Fatalf("first window = %+v", wins[0])
	}
	if wins[1].StartMS != 99700 {
		t.Fatalf("a 40 s segment must be skipped; second window = %+v", wins[1])
	}
}

// writeTestWAV writes a 16 kHz mono 16-bit WAV of n samples, with a LIST
// chunk before its data, where sample i has the value i.
func writeTestWAV(t *testing.T, path string, n int) {
	t.Helper()
	var b []byte
	data := make([]byte, 2*n)
	for i := 0; i < n; i++ {
		binary.LittleEndian.PutUint16(data[2*i:], uint16(i))
	}
	b = append(b, "RIFF"...)
	b = binary.LittleEndian.AppendUint32(b, uint32(4+24+14+8+len(data)))
	b = append(b, "WAVEfmt "...)
	b = binary.LittleEndian.AppendUint32(b, 16)
	b = binary.LittleEndian.AppendUint16(b, 1)
	b = binary.LittleEndian.AppendUint16(b, 1)
	b = binary.LittleEndian.AppendUint32(b, 16000)
	b = binary.LittleEndian.AppendUint32(b, 32000)
	b = binary.LittleEndian.AppendUint16(b, 2)
	b = binary.LittleEndian.AppendUint16(b, 16)
	b = append(b, "LIST"...)
	b = binary.LittleEndian.AppendUint32(b, 5)
	b = append(b, "INFOx\x00"...)
	b = append(b, "data"...)
	b = binary.LittleEndian.AppendUint32(b, uint32(len(data)))
	b = append(b, data...)
	if err := os.WriteFile(path, b, 0o600); err != nil {
		t.Fatal(err)
	}
}

func TestPCMWAVCut(t *testing.T) {
	dir := t.TempDir()
	in := filepath.Join(dir, "in.wav")
	writeTestWAV(t, in, 16000*3)
	w, err := openPCMWAV(in)
	if err != nil {
		t.Fatal(err)
	}
	defer w.Close()
	out := filepath.Join(dir, "cut.wav")
	if err := w.cut(out, 1000, 1500); err != nil {
		t.Fatal(err)
	}
	b, err := os.ReadFile(out)
	if err != nil {
		t.Fatal(err)
	}
	if len(b) != 44+16000 || string(b[0:4]) != "RIFF" || string(b[36:40]) != "data" {
		t.Fatalf("cut is %d bytes", len(b))
	}
	if first := binary.LittleEndian.Uint16(b[44:]); first != 16000 {
		t.Fatalf("first sample = %d, want 16000", first)
	}
	if err := validateWAVFile(out); err != nil {
		t.Fatal(err)
	}
	if info, _ := os.Stat(out); info.Mode().Perm() != 0o600 {
		t.Fatalf("cut mode = %v", info.Mode().Perm())
	}
	if err := w.cut(filepath.Join(dir, "late.wav"), 9000, 9500); err == nil {
		t.Fatal("a window past the end must fail")
	}
}

// fakeDutchWhisper is a whisper-cli stand-in that records every command
// line and checks for a leaked test name in the environment, answers --help (with --prompt-file when "patched"
// exists next to it), reports a detected language for -l auto, and writes
// -ojf JSON: a first pass with an unsure name and number, and a second look
// that hears the number surely and the name the hinted way.
const fakeDutchWhisper = `#!/bin/sh
set -eu
d="$(dirname "$0")"
echo "$*" >> "$d/argv.log"
if env | grep -q Jansen; then echo Jansen >> "$d/env.log"; fi
if [ "${1:-}" = "--help" ]; then
  if [ -f "$d/patched" ]; then echo "  --prompt-file FNAME" >&2; fi
  echo "usage: whisper-cli" >&2
  exit 0
fi
lang=""; outs=""; prompt=""
while [ $# -gt 0 ]; do
  case "$1" in
    -l) lang="$2"; shift 2 ;;
    -of) outs="$outs $2"; shift 2 ;;
    --prompt-file) prompt="$2"; shift 2 ;;
    *) shift ;;
  esac
done
if [ -n "$prompt" ] && [ -f "$d/reject-prompt" ]; then exit 1; fi
if [ -n "$prompt" ]; then cat "$prompt" > "$d/prompt.seen"; ls -l "$prompt" > "$d/prompt.mode"; fi
if [ "$lang" = "auto" ]; then
  echo "whisper_full_with_state: auto-detected language: $(cat "$d/detect") (p = $(cat "$d/detect_p"))" >&2
  lang="$(cat "$d/detect")"
fi
for out in $outs; do
  case "$out" in
    *-check/*)
      printf '{"result":{"language":"%s"},"transcription":[{"offsets":{"from":0,"to":2600},"text":" Met Jansen, order 4711.","tokens":[{"text":" Met","p":0.99},{"text":" Jansen","p":0.9},{"text":",","p":0.9},{"text":" order","p":0.97},{"text":" 47","p":0.95},{"text":"11","p":0.95},{"text":".","p":0.9}]}]}\n' "$lang" > "$out.json"
      ;;
    *)
      printf '{"result":{"language":"%s"},"transcription":[{"offsets":{"from":1000,"to":3000},"text":" Met Janssen, order 4711.","tokens":[{"text":"[_BEG_]","p":1},{"text":" Met","p":0.99},{"text":" Jan","p":0.3},{"text":"ssen","p":0.9},{"text":",","p":0.9},{"text":" order","p":0.97},{"text":" 47","p":0.4},{"text":"11","p":0.9},{"text":".","p":0.9}]}]}\n' "$lang" > "$out.json"
      ;;
  esac
done
`

func setupFakeDutchWhisper(t *testing.T, patched bool) (bin, jobDir, wav, toolDir string) {
	t.Helper()
	toolDir = t.TempDir()
	bin = filepath.Join(toolDir, "whisper-cli")
	if err := os.WriteFile(bin, []byte(fakeDutchWhisper), 0o755); err != nil {
		t.Fatal(err)
	}
	if patched {
		if err := os.WriteFile(filepath.Join(toolDir, "patched"), nil, 0o600); err != nil {
			t.Fatal(err)
		}
	}
	jobDir = t.TempDir()
	wav = filepath.Join(jobDir, "remote.wav")
	writeTestWAV(t, wav, 16000*5)
	return bin, jobDir, wav, toolDir
}

func readFile(t *testing.T, path string) string {
	t.Helper()
	b, err := os.ReadFile(path)
	if err != nil && !os.IsNotExist(err) {
		t.Fatal(err)
	}
	return string(b)
}

func TestTranscribeSecondLookWithStockWhisper(t *testing.T) {
	bin, jobDir, wav, toolDir := setupFakeDutchWhisper(t, false)
	base := &whisperRunner{BinPath: bin, ModelPath: "/m.bin", VADModel: "/vad.bin", Language: "nl", Timeout: 5 * time.Minute}
	tr := withVocabulary(base, []string{"Jansen"})
	got, err := tr.Transcribe(context.Background(), contract.WorkerTrackRemote, wav, jobDir)
	if err != nil {
		t.Fatal(err)
	}
	if got.Language != "nl" || len(got.Segments) != 1 {
		t.Fatalf("got %+v", got)
	}
	if want := "Met Janssen (? Jansen), order 4711."; got.Segments[0].Text != want {
		t.Fatalf("text = %q, want %q", got.Segments[0].Text, want)
	}
	argv := readFile(t, filepath.Join(toolDir, "argv.log"))
	if strings.Contains(argv, "--prompt-file") || strings.Contains(argv, "--prompt") {
		t.Fatalf("stock whisper-cli must get no prompt:\n%s", argv)
	}
	for _, override := range []string{"-vp ", "-vsd ", "-vspd ", "-vt "} {
		if strings.Contains(argv, override) {
			t.Errorf("unexpected Silero override %q", override)
		}
	}
	for _, want := range []string{"-ojf", "--vad -vm /vad.bin", "-bs 8"} {
		if !strings.Contains(argv, want) {
			t.Errorf("argv lacks %q:\n%s", want, argv)
		}
	}
	assertNoHintLeak(t, toolDir, jobDir)
}

func TestTranscribeSecondLookReadsHintsFromPrivateFile(t *testing.T) {
	bin, jobDir, wav, toolDir := setupFakeDutchWhisper(t, true)
	tr := withVocabulary(&whisperRunner{BinPath: bin, ModelPath: "/m.bin", Language: "nl", Timeout: 5 * time.Minute}, []string{"Jansen", "Order"})
	got, err := tr.Transcribe(context.Background(), contract.WorkerTrackRemote, wav, jobDir)
	if err != nil {
		t.Fatal(err)
	}
	if want := "Met Janssen (? Jansen), order 4711."; got.Segments[0].Text != want {
		t.Fatalf("text = %q, want %q", got.Segments[0].Text, want)
	}
	if seen := readFile(t, filepath.Join(toolDir, "prompt.seen")); seen != "Jansen, Order." {
		t.Fatalf("prompt = %q", seen)
	}
	if mode := readFile(t, filepath.Join(toolDir, "prompt.mode")); !strings.HasPrefix(mode, "-rw-------") {
		t.Fatalf("prompt file mode: %s", mode)
	}
	assertNoHintLeak(t, toolDir, jobDir)
}

func assertNoHintLeak(t *testing.T, toolDir, jobDir string) {
	t.Helper()
	for _, f := range []string{"argv.log", "env.log"} {
		if strings.Contains(readFile(t, filepath.Join(toolDir, f)), "Jansen") {
			t.Fatalf("a hint reached whisper-cli's %s", f)
		}
	}
	if _, err := os.Stat(filepath.Join(jobDir, "whisper-remote-check")); !os.IsNotExist(err) {
		t.Fatalf("second-look folder left behind: %v", err)
	}
}

func TestTranscribeAutoIsDutchFirst(t *testing.T) {
	for _, tc := range []struct {
		detect, p, wantLang string
		wantPasses          int
	}{
		{"de", "0.400000", "nl", 3}, // unsure German: decoded again as Dutch (+ second look)
		{"en", "0.970000", "en", 2}, // sure English: kept (+ second look)
		{"nl", "0.300000", "nl", 2},
	} {
		t.Run(tc.detect, func(t *testing.T) {
			bin, jobDir, wav, toolDir := setupFakeDutchWhisper(t, false)
			_ = os.WriteFile(filepath.Join(toolDir, "detect"), []byte(tc.detect), 0o600)
			_ = os.WriteFile(filepath.Join(toolDir, "detect_p"), []byte(tc.p), 0o600)
			w := &whisperRunner{BinPath: bin, ModelPath: "/m.bin", Language: "auto", Timeout: 5 * time.Minute}
			got, err := w.Transcribe(context.Background(), contract.WorkerTrackOwner, wav, jobDir)
			if err != nil {
				t.Fatal(err)
			}
			if got.Language != tc.wantLang {
				t.Fatalf("language = %q, want %q", got.Language, tc.wantLang)
			}
			lines := strings.Split(strings.TrimSpace(readFile(t, filepath.Join(toolDir, "argv.log"))), "\n")
			if len(lines) != tc.wantPasses {
				t.Fatalf("passes = %d, want %d:\n%s", len(lines), tc.wantPasses, strings.Join(lines, "\n"))
			}
			if !strings.Contains(lines[0], "-l auto") || strings.Contains(lines[0], "-np") {
				t.Fatalf("auto pass must keep whisper's log on: %s", lines[0])
			}
		})
	}
}

func TestTranscribeKeepsForcedLanguage(t *testing.T) {
	bin, jobDir, wav, toolDir := setupFakeDutchWhisper(t, false)
	w := &whisperRunner{BinPath: bin, ModelPath: "/m.bin", Language: "de", Timeout: 5 * time.Minute}
	got, err := w.Transcribe(context.Background(), contract.WorkerTrackOwner, wav, jobDir)
	if err != nil {
		t.Fatal(err)
	}
	argv := readFile(t, filepath.Join(toolDir, "argv.log"))
	if got.Language != "de" || strings.Contains(argv, "-l nl") || strings.Contains(argv, "-l auto") {
		t.Fatalf("forced language changed: %q\n%s", got.Language, argv)
	}
}

func TestTranscribeSkipsExtraPassesWhenTimeIsShort(t *testing.T) {
	bin, jobDir, wav, toolDir := setupFakeDutchWhisper(t, false)
	_ = os.WriteFile(filepath.Join(toolDir, "detect"), []byte("de"), 0o600)
	_ = os.WriteFile(filepath.Join(toolDir, "detect_p"), []byte("0.400000"), 0o600)
	w := &whisperRunner{BinPath: bin, ModelPath: "/m.bin", Language: "auto", Timeout: 20 * time.Second}
	got, err := w.Transcribe(context.Background(), contract.WorkerTrackOwner, wav, jobDir)
	if err != nil {
		t.Fatal(err)
	}
	if passes := strings.Count(readFile(t, filepath.Join(toolDir, "argv.log")), "\n"); passes != 1 {
		t.Fatalf("passes = %d, want 1 inside a 20 s budget", passes)
	}
	// The first pass stands, marks and all.
	if got.Language != "de" || got.Segments[0].Text != "Met Janssen (?), order 4711 (?)." {
		t.Fatalf("got %q %q", got.Language, got.Segments[0].Text)
	}
}

func TestHintsDoNotChangeClearlySpokenCommonWordsOrNumbers(t *testing.T) {
	s := reviewed([]string{"Maart", "4712", "Jansen"}, tok(" Ik", .95), tok(" wil", .95), tok(" maar", .95), tok(" 4711", .97), tok(" Janssen.", .95))
	if got := markedText(s.Words); got != "Ik wil maar 4711 Janssen (? Jansen)." {
		t.Fatal(got)
	}
	if isSubtitleCredit("Heeft u de video op Amara.org al gezien?") {
		t.Fatal("dropped a real question")
	}
}

func TestReviewKeepsUtteranceIfTokensAreIncomplete(t *testing.T) {
	raw := []byte(`{"result":{"language":"nl"},"transcription":[{"offsets":{"from":0,"to":3500},"text":" Geen afspraak met Jan.","tokens":[{"text":" afspraak","p":0.4},{"text":" met","p":0.99},{"text":" Jan.","p":0.8}]}]}`)
	got, err := parseWhisperJSON(raw, "remote", "nl")
	if err != nil || len(got.Segments) != 1 || got.Segments[0].Text != "Geen afspraak met Jan." {
		t.Fatal("dropped a negation", err)
	}
}

func TestSecondListenRequiresMatchingContext(t *testing.T) {
	first := reviewed(nil, tok(" Eerst", 0.9), tok(" 1250", 0.2))
	next := reviewed(nil, tok(" Nu", 0.9), tok(" 1250", 0.2))
	again := wordsFromTokens([]whisperToken{tok(" Eerst", 0.9), tok(" 12,50", 0.95), tok(" Nu", 0.9), tok(" 1250", 0.95)})
	applySecondLook([]*speechSegment{first, next}, again)
	if markedText(first.Words) != "Eerst 1250 (? 12,50)" || markedText(next.Words) != "Nu 1250" {
		t.Fatal(markedText(first.Words), markedText(next.Words))
	}
	duplicate := reviewed(nil, tok(" Met", 0.9), tok(" Jansen", 0.2), tok(" Jansen", 0.2))
	applySecondLook([]*speechSegment{duplicate}, wordsFromTokens([]whisperToken{tok(" Met", 0.95), tok(" Jansen", 0.95)}))
	if got := markedText(duplicate.Words); got != "Met Jansen (?) Jansen (?)" {
		t.Fatal("ambiguous repetition was confirmed", got)
	}
}

func TestSpellingHintCannotConfirmAmountOrBarelyAudibleName(t *testing.T) {
	s := reviewed([]string{"Jansen", "1250"}, tok(" Met", 0.9), tok(" Jansen", 0.1), tok(" over", 0.9), tok(" 1250", 0.4))
	if got := markedText(s.Words); got != "Met Jansen (?) over 1250 (?)" {
		t.Fatal(got)
	}
}

func TestDutchPromptWithVADIsPrivateAndIndependentOfSecondListen(t *testing.T) {
	for _, lang := range []string{"nl", "auto"} {
		t.Run(lang, func(t *testing.T) {
			bin, jobDir, wav, tools := setupFakeDutchWhisper(t, true)
			if lang == "auto" {
				if err := os.WriteFile(filepath.Join(tools, "detect"), []byte("nl"), 0600); err != nil {
					t.Fatal(err)
				}
				if err := os.WriteFile(filepath.Join(tools, "detect_p"), []byte("0.95"), 0600); err != nil {
					t.Fatal(err)
				}
			}
			w := withVocabulary(&whisperRunner{BinPath: bin, ModelPath: "/m.bin", VADModel: "/vad.bin", Language: lang, Timeout: 5 * time.Minute}, []string{"Jansen", "4711"})
			got, err := w.Transcribe(context.Background(), contract.WorkerTrackRemote, wav, jobDir)
			if err != nil || len(got.Segments) != 1 {
				t.Fatal("missing speech", err)
			}
			argv := readFile(t, filepath.Join(tools, "argv.log"))
			if strings.Count(argv, "--prompt-file") != 1 || !strings.Contains(argv, "whisper-remote-hints.txt") || !strings.Contains(argv, "whisper-remote-check") {
				t.Fatal("expected hints only on the first pass")
			}
			if readFile(t, filepath.Join(tools, "prompt.seen")) != "Jansen." {
				t.Fatal("expected only a spelling hint")
			}
			if _, err := os.Stat(filepath.Join(jobDir, "whisper-remote-hints.txt")); !os.IsNotExist(err) {
				t.Fatal("first pass left a prompt on disk")
			}
			assertNoHintLeak(t, tools, jobDir)
		})
	}
}

func TestDutchPromptFailureKeepsUnpromptedTrack(t *testing.T) {
	bin, jobDir, wav, tools := setupFakeDutchWhisper(t, true)
	if err := os.WriteFile(filepath.Join(tools, "reject-prompt"), nil, 0600); err != nil {
		t.Fatal(err)
	}
	w := withVocabulary(&whisperRunner{BinPath: bin, ModelPath: "/m.bin", VADModel: "/vad.bin", Language: "nl", Timeout: 5 * time.Minute}, []string{"Jansen"})
	got, err := w.Transcribe(context.Background(), contract.WorkerTrackRemote, wav, jobDir)
	if err != nil || len(got.Segments) != 1 || !strings.Contains(got.Segments[0].Text, "Janssen (? Jansen)") {
		t.Fatal("lost speech after failed hint prompt", err)
	}
	if !strings.Contains(readFile(t, filepath.Join(tools, "argv.log")), "whisper-remote-plain") {
		t.Fatal("missing plain retry")
	}
	assertNoHintLeak(t, tools, jobDir)
}

func TestHintPromptPrioritizesRecentlySavedAndCallContextWithinCap(t *testing.T) {
	vocab := []string{"Hoogendijk Installatietechniek", "Femke Verhoeven", "Van der Meulen"}
	for i := 0; i < 60; i++ {
		vocab = append(vocab, "OuderContact"+string(rune('A'+i%26))+string(rune('a'+i/26)))
	}
	vocab = append(vocab, "De Wilgenhof", "Noor El Amrani")

	// Pass 1 without prior context: newly saved spellings (at the end of
	// Link's vocabulary list) come first and fit inside the 480-byte cap.
	p1 := hintPromptWithContext(vocab, nil, nil)
	if len(p1) > maxHintPromptBytes || !strings.HasPrefix(p1, "Noor El Amrani, De Wilgenhof, ") {
		t.Fatalf("pass 1 prompt = %q (%d bytes)", p1, len(p1))
	}
	if strings.Contains(p1, "Femke Verhoeven") {
		t.Fatalf("old entry should have been beyond 480-byte cap without call context: %q", p1)
	}

	// Track 2 with Track 1 context: older saved contacts heard or closely
	// resembled on Track 1 jump ahead of newer unrelated contacts, while
	// Dutch stopwords ("van", "der", "het") do not falsely promote Van der Meulen.
	prior := []contract.WorkerSegment{
		{Track: contract.WorkerTrackRemote, Text: "Goedemorgen, ik bel van het kantoor met Femke Verhoeve (? Verhoeven) namens Hoogendijk."},
	}
	p2 := hintPromptWithContext(vocab, nil, prior)
	if len(p2) > maxHintPromptBytes {
		t.Fatalf("pass 2 prompt exceeds cap: %d bytes", len(p2))
	}
	if !strings.HasPrefix(p2, "Femke Verhoeven, Hoogendijk Installatietechniek, Noor El Amrani, ") {
		t.Fatalf("call-relevant prompt = %q", p2)
	}
	if strings.Contains(p2, "Van der Meulen") {
		t.Fatalf("stopwords falsely promoted Van der Meulen: %q", p2)
	}
}

func TestReviewPrefersContactPartnerThenRecencyOnTie(t *testing.T) {
	// "Jan Meijer" is saved AFTER "Ingrid Meyer" (higher recency index).
	vocab := sanitizeVocabulary([]string{"Ingrid Meyer", "Jan Meijer"})

	// Without a first name, recency breaks the sound-key tie in favor of Meijer.
	noFirst := reviewed(vocab, tok(" Met", 0.99), tok(" mevrouw", 0.99), tok(" Meier.", 0.95))
	if got := markedText(noFirst.Words); got != "Met mevrouw Meier (? Meijer)." {
		t.Fatalf("recency tie-break = %q", got)
	}

	// With "Ingrid" in the same segment, contact relevance beats recency.
	withPartner := reviewed(vocab, tok(" Met", 0.99), tok(" Ingrid", 0.99), tok(" Meier.", 0.95))
	if got := markedText(withPartner.Words); got != "Met Ingrid Meier (? Meyer)." {
		t.Fatalf("same-segment partner tie-break = %q", got)
	}

	// Even lowercase right next to the contact's partner word gets the hint.
	lowerPartner := reviewed(vocab, tok(" Met", 0.99), tok(" Ingrid", 0.99), tok(" meier.", 0.95))
	if got := markedText(lowerPartner.Words); got != "Met Ingrid meier (? Meyer)." {
		t.Fatalf("lowercase adjacent partner = %q", got)
	}

	// Cross-track partner context from Track 1 also breaks the tie on Track 2.
	track2 := &speechSegment{StartMS: 3000, EndMS: 5000, Words: wordsFromTokens([]whisperToken{
		tok(" Dag", 0.99), tok(" mevrouw", 0.99), tok(" Meier.", 0.95),
	})}
	reviewWordsWithContext([]*speechSegment{track2}, vocab, []contract.WorkerSegment{
		{Track: contract.WorkerTrackRemote, Text: "Goedemorgen, u spreekt met Ingrid."},
	}, "nl")
	if got := markedText(track2.Words); got != "Dag mevrouw Meier (? Meyer)." {
		t.Fatalf("cross-track partner tie-break = %q", got)
	}
}

func TestTwoTrackCallPromotesTrack1VocabularyWithoutBreakingSecondListenIndependence(t *testing.T) {
	toolDir := t.TempDir()
	bin := filepath.Join(toolDir, "whisper-cli")
	script := `#!/bin/sh
set -eu
d="$(dirname "$0")"
echo "$*" >> "$d/argv.log"
if [ "${1:-}" = "--help" ]; then
  echo "  --prompt-file FNAME" >&2
  exit 0
fi
outs=""; prompt=""
while [ $# -gt 0 ]; do
  case "$1" in
    -of) outs="$outs $2"; shift 2 ;;
    --prompt-file) prompt="$2"; shift 2 ;;
    *) shift ;;
  esac
done
for out in $outs; do
  base="$(basename "$out")"
  if [ -n "$prompt" ]; then cp "$prompt" "$d/prompt-${base}.seen"; fi
  case "$out" in
    *-check/*)
      printf '{"result":{"language":"nl"},"transcription":[{"offsets":{"from":0,"to":2000},"text":" Met Femke Verhoeven.","tokens":[{"text":" Met","p":0.99},{"text":" Femke","p":0.99},{"text":" Verhoeven.","p":0.92}]}]}\n' > "$out.json"
      ;;
    *whisper-remote*)
      printf '{"result":{"language":"nl"},"transcription":[{"offsets":{"from":1000,"to":3000},"text":" Met Femke Verhoeve.","tokens":[{"text":" Met","p":0.99},{"text":" Femke","p":0.99},{"text":" Verhoeve.","p":0.40}]}]}\n' > "$out.json"
      ;;
    *whisper-owner*)
      printf '{"result":{"language":"nl"},"transcription":[{"offsets":{"from":3500,"to":5000},"text":" Dag mevrouw Verhoeven.","tokens":[{"text":" Dag","p":0.99},{"text":" mevrouw","p":0.99},{"text":" Verhoeven.","p":0.95}]}]}\n' > "$out.json"
      ;;
  esac
done
`
	if err := os.WriteFile(bin, []byte(script), 0o755); err != nil {
		t.Fatal(err)
	}
	jobDir := t.TempDir()
	remoteWAV := filepath.Join(jobDir, "remote.wav")
	ownerWAV := filepath.Join(jobDir, "owner.wav")
	writeTestWAV(t, remoteWAV, 16000*6)
	writeTestWAV(t, ownerWAV, 16000*6)

	vocab := []string{"Femke Verhoeven"}
	for i := 0; i < 60; i++ {
		vocab = append(vocab, "RecenteNaam"+string(rune('A'+i%26))+string(rune('a'+i/26)))
	}
	base := &whisperRunner{BinPath: bin, ModelPath: "/m.bin", VADModel: "/vad.bin", Language: "nl", Timeout: 5 * time.Minute}
	w := &worker{
		transcriber: withVocabulary(base, vocab),
		language:    "nl",
	}
	res, _, err := w.processLocalTracks(context.Background(), contract.DirectionInbound,
		[]contract.WorkerTrack{contract.WorkerTrackRemote, contract.WorkerTrackOwner},
		map[contract.WorkerTrack]string{contract.WorkerTrackRemote: remoteWAV, contract.WorkerTrackOwner: ownerWAV},
		jobDir)
	if err != nil {
		t.Fatalf("processLocalTracks: %v", err)
	}
	if len(res.Segments) != 2 || res.Segments[0].Text != "Met Femke Verhoeve (? Verhoeven)." {
		t.Fatalf("segments = %+v", res.Segments)
	}
	// Track 1 got newest spellings (Femke Verhoeven was beyond 480 bytes).
	pRemote := readFile(t, filepath.Join(toolDir, "prompt-whisper-remote.seen"))
	if strings.Contains(pRemote, "Femke Verhoeven") || len(pRemote) > maxHintPromptBytes {
		t.Fatalf("remote prompt = %q (%d bytes)", pRemote, len(pRemote))
	}
	// Track 2 promoted Femke Verhoeven to the front of its 480-byte prompt.
	pOwner := readFile(t, filepath.Join(toolDir, "prompt-whisper-owner.seen"))
	if !strings.HasPrefix(pOwner, "Femke Verhoeven, ") || len(pOwner) > maxHintPromptBytes {
		t.Fatalf("owner prompt = %q (%d bytes)", pOwner, len(pOwner))
	}
	// Pass 2 (second listen on remote) ran WITHOUT --prompt-file (independent check).
	argv := readFile(t, filepath.Join(toolDir, "argv.log"))
	for _, line := range strings.Split(strings.TrimSpace(argv), "\n") {
		if strings.Contains(line, "whisper-remote-check") && strings.Contains(line, "--prompt-file") {
			t.Fatalf("second listen must stay independent when first pass had a prompt: %s", line)
		}
	}
	// Base runner was never mutated.
	if base.vocab != nil || base.prior != nil {
		t.Fatalf("shared runner mutated: vocab=%v prior=%v", base.vocab, base.prior)
	}
}
