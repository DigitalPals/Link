package main

import (
	"bytes"
	"context"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

func TestParseWhisperJSONAndMergeOrder(t *testing.T) {
	remoteJSON := []byte(`{
		"result": {"language": "nl"},
		"transcription": [
			{"offsets": {"from": 2000, "to": 4500}, "text": "  Goedemiddag,   kan ik morgen langskomen?\n"},
			{"offsets": {"from": 4600, "to": 5000}, "text": " [BLANK_AUDIO] "},
			{"offsets": {"from": 8000, "to": 9500}, "text": "Prima, tot morgen tien uur."}
		]
	}`)
	ownerJSON := []byte(`{
		"result": {"language": "nl"},
		"transcription": [
			{"timestamps": {"from": "00:00:00,400", "to": "00:00:01,500"}, "text": "Met Alex."},
			{"offsets": {"from": 2000, "to": 4500}, "text": "Ja hoor."},
			{"offsets": {"from": 5100, "to": 7800}, "text": "Morgen om tien uur past goed."}
		]
	}`)

	rTrack, err := parseWhisperJSON(remoteJSON, contract.WorkerTrackRemote, "nl")
	if err != nil {
		t.Fatalf("parse remote: %v", err)
	}
	oTrack, err := parseWhisperJSON(ownerJSON, contract.WorkerTrackOwner, "nl")
	if err != nil {
		t.Fatalf("parse owner: %v", err)
	}

	lang, merged := mergeTrackTranscripts([]TrackTranscript{oTrack, rTrack}, "nl")
	if lang != "nl" {
		t.Fatalf("language = %q, want nl", lang)
	}
	if len(merged) != 5 {
		t.Fatalf("len(merged) = %d, want 5: %+v", len(merged), merged)
	}

	wantOrder := []struct {
		track   contract.WorkerTrack
		startMS int64
		text    string
	}{
		{contract.WorkerTrackOwner, 400, "Met Alex."},
		// Same start_ms and end_ms (2000..4500): remote comes before owner deterministically.
		{contract.WorkerTrackRemote, 2000, "Goedemiddag, kan ik morgen langskomen?"},
		{contract.WorkerTrackOwner, 2000, "Ja hoor."},
		{contract.WorkerTrackOwner, 5100, "Morgen om tien uur past goed."},
		{contract.WorkerTrackRemote, 8000, "Prima, tot morgen tien uur."},
	}
	for i, w := range wantOrder {
		g := merged[i]
		if g.Track != w.track || g.StartMS != w.startMS || g.Text != w.text {
			t.Errorf("segment[%d] = %+v, want track=%s start=%d text=%q", i, g, w.track, w.startMS, w.text)
		}
	}
}

func TestAutoLanguageSelectsDominantTrack(t *testing.T) {
	tracks := []TrackTranscript{
		{
			Language: "nl",
			Segments: []contract.WorkerSegment{{Track: contract.WorkerTrackOwner, StartMS: 0, EndMS: 500, Text: "Hi"}},
		},
		{
			Language: "en",
			Segments: []contract.WorkerSegment{{Track: contract.WorkerTrackRemote, StartMS: 600, EndMS: 4000, Text: "Hello, calling about your delivery scheduled for Friday morning."}},
		},
	}
	lang, _ := mergeTrackTranscripts(tracks, "auto")
	if lang != "en" {
		t.Fatalf("auto language = %q, want en", lang)
	}
	// Empty tracks under auto fall back to nl.
	lang, _ = mergeTrackTranscripts(nil, "auto")
	if lang != "nl" {
		t.Fatalf("empty auto language = %q, want nl", lang)
	}
}

func TestValidateLlamaArgsNeverMmap(t *testing.T) {
	l := &llamaSummarizer{
		BinPath:          "/opt/link-ai/llama.cpp/bin/llama-cli",
		PrimaryModelPath: "/var/lib/link-ai/models/gemma-4-31B_q4_0-it.gguf",
		Threads:          8,
		CtxSize:          8192,
	}
	args := l.buildLlamaArgs(l.PrimaryModelPath, "/tmp/sys", "/tmp/prompt", "/tmp/out", 512)
	if err := validateLlamaArgs(args); err != nil {
		t.Fatalf("buildLlamaArgs failed never-mmap check: %v (args=%v)", err, args)
	}

	// Verify -lm none, -lzm off, and --offline are present and --no-mmap is NOT
	// (llama.cpp b13171 rejects --no-mmap).
	joined := " " + strings.Join(args, " ") + " "
	for _, want := range []string{" -lm none ", " -lzm off ", " --offline ", " --reasoning off ", " -st "} {
		if !strings.Contains(joined, want) {
			t.Errorf("args missing %q: %v", strings.TrimSpace(want), args)
		}
	}
	if strings.Contains(joined, " --no-mmap ") {
		t.Errorf("args contain --no-mmap which llama.cpp b13171 rejects: %v", args)
	}

	for _, bad := range [][]string{
		{"-m", "model.gguf"},
		{"-m", "model.gguf", "-lm", "none"},
		{"-m", "model.gguf", "-lm", "none", "-lzm", "on"},
		{"-m", "model.gguf", "-lm", "none", "--lazy-mode=on"},
		{"-m", "model.gguf", "-lm", "auto", "-lzm", "off"},
		{"-m", "model.gguf", "-lm", "mmap", "-lzm", "off"},
		{"-m", "model.gguf", "-lm", "mmap+mlock", "-lzm", "off"},
		{"-m", "model.gguf", "-lm", "none", "-lzm", "off", "--mmap"},
		{"-m", "model.gguf", "--load-mode=mmap", "-lzm", "off"},
		{"-m", "model.gguf", "-lm"},
		{"-m", "model.gguf", "-lm", "none", "-lzm"},
	} {
		if err := validateLlamaArgs(bad); err == nil {
			t.Errorf("validateLlamaArgs(%v) accepted unsafe args", bad)
		}
	}
}

func TestLlamaSubprocessEnforcesNeverMmapAndFallback(t *testing.T) {
	dir := t.TempDir()
	primaryModel := filepath.Join(dir, "gemma-4-31B_q4_0-it.gguf")
	fallbackModel := filepath.Join(dir, "gemma-4-26B_q4_0-it.gguf")
	_ = os.WriteFile(primaryModel, []byte("fake31b"), 0o600)
	_ = os.WriteFile(fallbackModel, []byte("fake26b"), 0o600)

	argsLog := filepath.Join(dir, "invocations.log")
	fakeLlama := filepath.Join(dir, "fake-llama-cli")
	script := `#!/bin/sh
set -eu
echo "ENV_LM=${LLAMA_ARG_LOAD_MODE:-} ENV_LZM=${LLAMA_ARG_LAZY_MODE:-} ARGS=$*" >> "` + argsLog + `"
model=""
out=""
while [ $# -gt 0 ]; do
  case "$1" in
    -m) model="$2"; shift 2 ;;
    -o) out="$2"; shift 2 ;;
    *) shift ;;
  esac
done
case "$model" in
  *31B*)
    echo "simulated 31B failure" >&2
    exit 1
    ;;
  *26B*)
    printf 'De beller vroeg om vrijdag terug te bellen.\n\nTerugbellen: vrijdagochtend.\n' > "$out"
    exit 0
    ;;
esac
exit 1
`
	if err := os.WriteFile(fakeLlama, []byte(script), 0o755); err != nil {
		t.Fatal(err)
	}

	// Poison the parent env to prove withEnvOverrides strips mmap!
	t.Setenv("LLAMA_ARG_LOAD_MODE", "mmap")
	t.Setenv("LLAMA_ARG_LAZY_MODE", "on")

	l := &llamaSummarizer{
		BinPath:           fakeLlama,
		PrimaryModelPath:  primaryModel,
		FallbackModelPath: fallbackModel,
		Threads:           4,
		CtxSize:           4096,
		Timeout:           10 * time.Second,
	}
	jobDir := filepath.Join(dir, "job")
	_ = os.MkdirAll(jobDir, 0o700)

	secretPhrase := "GEHEIM_WOORD_NIET_IN_ARGV"
	segs := []contract.WorkerSegment{
		{Track: contract.WorkerTrackRemote, StartMS: 0, EndMS: 2000, Text: secretPhrase},
	}

	summary, model, err := l.Summarize(context.Background(), "nl", contract.DirectionInbound, segs, jobDir)
	if err != nil {
		t.Fatalf("Summarize with fallback failed: %v", err)
	}
	if model != "gemma-4-26B_q4_0-it" {
		t.Fatalf("model = %q, want gemma-4-26B_q4_0-it", model)
	}
	if !strings.Contains(summary, "Terugbellen: vrijdagochtend.") {
		t.Fatalf("unexpected summary: %q", summary)
	}

	rawLog, err := os.ReadFile(argsLog)
	if err != nil {
		t.Fatal(err)
	}
	lines := strings.Split(strings.TrimSpace(string(rawLog)), "\n")
	if len(lines) != 3 || !strings.Contains(lines[0], primaryModel) || !strings.Contains(lines[1], fallbackModel) || !strings.Contains(lines[2], fallbackModel) {
		t.Fatalf("expected 31B failure then two 26B passes, got %d:\n%s", len(lines), rawLog)
	}
	for i, line := range lines {
		if !strings.Contains(line, "ENV_LM=none ENV_LZM=off") {
			t.Errorf("invocation %d missing safe env overrides: %s", i, line)
		}
		if !strings.Contains(line, "-lm none -lzm off") {
			t.Errorf("invocation %d missing -lm none -lzm off: %s", i, line)
		}
		if strings.Contains(line, secretPhrase) {
			t.Errorf("invocation %d leaked transcript text into argv!", i)
		}
	}
}

func TestChunkingLongTranscriptAndRecursiveReduce(t *testing.T) {
	// Build a long transcript of 24 segments (~80 chars each = ~2000 chars total).
	var segs []contract.WorkerSegment
	for i := 0; i < 24; i++ {
		tr := contract.WorkerTrackRemote
		if i%2 == 1 {
			tr = contract.WorkerTrackOwner
		}
		segs = append(segs, contract.WorkerSegment{
			Track:   tr,
			StartMS: int64(i * 10000),
			EndMS:   int64(i*10000 + 8000),
			Text:    fmt.Sprintf("Dit is een langere Nederlandse zin nummer %02d over het project en de planning.", i+1),
		})
	}

	t.Run("multi-chunk map-reduce", func(t *testing.T) {
		var calls []string
		l := &llamaSummarizer{
			PrimaryModelPath: "/var/lib/link-ai/models/gemma-4-31B_q4_0-it.gguf",
			MaxChunkChars:    450,
			invoker: func(ctx context.Context, modelPath, sysPrompt, userPrompt string, maxTokens int, jobDir string, step int) (string, error) {
				calls = append(calls, userPrompt)
				if strings.Contains(userPrompt, "Partial summaries:") {
					return "Het gesprek ging over de projectplanning. Er zijn meerdere vervolgstappen besproken.\n\nAfspraak: maandag om 09:00.", nil
				}
				return fmt.Sprintf("Samenvatting deel %d.", step), nil
			},
		}
		summary, model, err := l.Summarize(context.Background(), "nl", contract.DirectionOutbound, segs, t.TempDir())
		if err != nil {
			t.Fatalf("Summarize: %v", err)
		}
		if model != "gemma-4-31B_q4_0-it" {
			t.Fatalf("model = %q", model)
		}
		// Expect multiple part calls + 1 combine call.
		if len(calls) < 4 {
			t.Fatalf("expected >= 4 calls (parts + combine), got %d", len(calls))
		}
		last := calls[len(calls)-1]
		if !strings.Contains(last, "Partial summaries:") {
			t.Fatalf("last call was not combine: %s", last)
		}
		for i := 0; i < len(calls)-1; i++ {
			if !strings.Contains(calls[i], "Part ") {
				t.Errorf("call %d was not a part summary", i)
			}
		}
		if !strings.Contains(summary, "Afspraak: maandag om 09:00.") {
			t.Fatalf("summary = %q", summary)
		}
	})

	t.Run("recursive reduction when partial summaries exceed budget", func(t *testing.T) {
		partCalls := 0
		combineCalls := 0
		l := &llamaSummarizer{
			PrimaryModelPath: "/var/lib/link-ai/models/gemma-4-31B_q4_0-it.gguf",
			MaxChunkChars:    320,
			invoker: func(ctx context.Context, modelPath, sysPrompt, userPrompt string, maxTokens int, jobDir string, step int) (string, error) {
				if strings.Contains(userPrompt, "Partial summaries:") {
					combineCalls++
					return "Eindsamenvatting van het lange gesprek.", nil
				}
				partCalls++
				// Return chunky part summaries on level 1 so combined > 320 chars,
				// then short ones on level 2.
				if partCalls <= 10 {
					return "Korte notitie over dit deel van het telefoongesprek met details.", nil
				}
				return "Kort.", nil
			},
		}
		summary, _, err := l.Summarize(context.Background(), "nl", contract.DirectionInbound, segs, t.TempDir())
		if err != nil {
			t.Fatalf("Summarize recursive: %v", err)
		}
		if combineCalls != 1 {
			t.Fatalf("combineCalls = %d, want 1", combineCalls)
		}
		if partCalls < 8 {
			t.Fatalf("expected recursive reduction calls, got only %d part calls", partCalls)
		}
		if summary != "Eindsamenvatting van het lange gesprek." {
			t.Fatalf("summary = %q", summary)
		}
	})
}

func TestCleanSummaryPlainText(t *testing.T) {
	raw := "<|thought|>Internal reasoning about the call.<|thought|>\n" +
		"## Samenvatting\n\n" +
		"**De garage** belde dat de auto klaar is. `APK` is goedgekeurd.\r\n\r\n\r\n" +
		"- **Afspraak:** morgen om 14:00 ophalen\n" +
		"* Terugbellen: niet nodig\n" +
		"```\n> EOF by user"

	got := cleanSummary(raw)
	want := "Samenvatting\n\nDe garage belde dat de auto klaar is. APK is goedgekeurd.\n\nAfspraak: morgen om 14:00 ophalen\nTerugbellen: niet nodig"
	if got != want {
		t.Fatalf("cleanSummary:\ngot:  %q\nwant: %q", got, want)
	}

	// Exact framing written by llama.cpp b13171's llama-cli -o <file>:
	framed := "User:\nCall direction: inbound\nTranscript:\n[00:00] Eigenaar: Hallo.\n\nAssistant:\n" +
		"De beller vroeg om een terugbelverzoek.\n\nTerugbellen: morgen om 10:00.\n"
	gotFramed := cleanSummary(framed)
	wantFramed := "De beller vroeg om een terugbelverzoek.\n\nTerugbellen: morgen om 10:00."
	if gotFramed != wantFramed {
		t.Fatalf("cleanSummary(framed):\ngot:  %q\nwant: %q", gotFramed, wantFramed)
	}

	// User-only echo with no Assistant reply must return empty (treated as failure).
	if gotEmpty := cleanSummary("User:\nCall direction: inbound\nTranscript:\n[00:00] Eigenaar: Hallo.\n"); gotEmpty != "" {
		t.Fatalf("cleanSummary(user-only) = %q, want empty", gotEmpty)
	}

	// Empty placeholder label lines ("Afspraak: Geen", "Nog onduidelijk: -") are dropped.
	placeholder := "Alex heeft de afspraak van vrijdag geannuleerd.\n\nAfspraak: Geen.\nJouw actie: Later bellen.\nNog onduidelijk: -"
	wantPlaceholder := "Alex heeft de afspraak van vrijdag geannuleerd.\n\nJouw actie: Later bellen."
	if got := cleanSummary(placeholder); got != wantPlaceholder {
		t.Fatalf("cleanSummary(placeholder):\ngot:  %q\nwant: %q", got, wantPlaceholder)
	}
}

// TestWhisperSegmentsStayWithinTheCap: a 2-hour recording can give
// Whisper segments that end (or start) past contract.MaxTranscriptOffsetMS;
// those starting past it are dropped and ends are clamped, so the result
// still validates.
func TestWhisperSegmentsStayWithinTheCap(t *testing.T) {
	capMS := contract.MaxTranscriptOffsetMS
	raw := []byte(fmt.Sprintf(`{
		"result": {"language": "nl"},
		"transcription": [
			{"offsets": {"from": 1000, "to": 2000}, "text": "Hallo."},
			{"offsets": {"from": %d, "to": %d}, "text": "Tot ziens."},
			{"offsets": {"from": %d, "to": %d}, "text": "Na het einde."}
		]
	}`, capMS-500, capMS+700, capMS+100, capMS+900))
	tt, err := parseWhisperJSON(raw, contract.WorkerTrackRemote, "nl")
	if err != nil {
		t.Fatal(err)
	}
	if len(tt.Segments) != 2 || tt.Segments[1].EndMS != capMS || tt.Segments[1].StartMS != capMS-500 {
		t.Fatalf("segments %+v", tt.Segments)
	}
	_, merged := mergeTrackTranscripts([]TrackTranscript{tt}, "nl")
	res := contract.WorkerResultRequest{Language: "nl", Segments: merged, Summary: "Een gesprek.",
		Models: contract.WorkerModels{STT: "whisper-large-v3", LLM: "gemma-4-31b"}}
	if fe := res.Validate(); fe != nil {
		t.Fatalf("result invalid: %v", fe)
	}
}

func TestSummarySpeakerRoles(t *testing.T) {
	for _, tc := range []struct {
		language, owner, other, action string
	}{
		{"nl", "Eigenaar", "Andere partij", `'Jouw' verwijst alleen naar de spreker met het label "Eigenaar"`},
		{"en", "Owner", "Other party", "'Your action' refers only to the speaker labelled 'Owner'"},
	} {
		t.Run(tc.language, func(t *testing.T) {
			turns := []contract.WorkerSegment{
				{Track: contract.WorkerTrackRemote, Text: "Hallo."},
				{Track: contract.WorkerTrack(contract.SpeakerAssistant), StartMS: 1000, Text: "OK."},
				{Track: contract.WorkerTrackOwner, StartMS: 2000, Text: "Hi."},
			}
			chunks := chunkTranscript(turns, tc.language, 1000)
			want := "[00:00] " + tc.other + ": Hallo.\n[00:01] Link (AI): OK.\n[00:02] " + tc.owner + ": Hi."
			if len(chunks) != 1 || chunks[0].Text != want {
				t.Fatalf("unexpected speaker labels: %+v", chunks)
			}
			final := buildFinalSystemPrompt(tc.language, summaryShort)
			if !strings.Contains(final, tc.action) {
				t.Error("missing owner action rule")
			}
			for _, prompt := range []string{evidencePrompt, buildPartSystemPrompt(tc.language, summaryLong), final, buildCombineSystemPrompt(tc.language, summaryLong)} {
				if strings.Contains(prompt, "Alex") {
					t.Error("summary prompt assumes a personal name")
				}
			}
		})
	}
}

func TestDutchEvidenceAndFinalSummary(t *testing.T) {
	turns := []contract.WorkerSegment{
		{Track: "remote", Text: "Zullen we maandag om tien uur afspreken?"},
		{Track: "owner", Text: "Nee, ik kan pas donderdag om half drie."},
		{Track: "remote", Text: "Dat is goed. Ik stuur de offerte."},
	}
	calls := 0
	l := llamaSummarizer{PrimaryModelPath: "test", invoker: func(_ context.Context, _, sys, user string, _ int, _ string, step int) (string, error) {
		calls++
		if step == 1 {
			if sys != evidencePrompt || !strings.Contains(user, turns[2].Text) {
				t.Error("missing extraction")
			}
			return "maandag om tien uur\nJan belt om 14:45.\ndonderdag om half drie\nIk stuur de offerte.", nil
		}
		if !strings.Contains(sys, "Dutch") || !strings.Contains(sys, "Nog onduidelijk:") || !strings.Contains(sys, "cancellations") || strings.Contains(user, "Jan") || strings.Contains(user, "14:45") || !strings.Contains(user, "* [00:00] Eigenaar: Nee,") || !strings.Contains(user, "* [00:00] Andere partij: Dat is goed.") {
			t.Fatal("unverified evidence or missing speaker", user)
		}
		return "De afspraak is verplaatst naar donderdag.\n\nActie andere partij: De offerte sturen.", nil
	}}
	got, _, err := l.Summarize(context.Background(), "nl", contract.DirectionInbound, turns, t.TempDir())
	if err != nil || calls != 2 || contract.ShortSummary(got) != "De afspraak is verplaatst naar donderdag." {
		t.Fatal(got, err, calls)
	}
	if strings.Contains(buildFinalSystemPrompt("en", summaryShort), "Jouw actie:") {
		t.Error("Dutch labels in English summary")
	}
}

func TestSummaryWithholdsUncertainNamesAndAmounts(t *testing.T) {
	s := contract.WorkerSegment{Track: "remote", Text: "Met Janssen (? Jansen). De prijs is niet (?) 43,50 (?) maar 42 euro."}
	line := formatSegmentLine(s, "nl")
	if line != "[00:00] Andere partij: Met [?]. De prijs is niet (?) [?] maar 42 euro." || !strings.Contains(s.Text, "Janssen") {
		t.Fatal(line)
	}
	s.Text = "Met Jansen. De prijs is 42 euro."
	if !strings.Contains(formatSegmentLine(s, "nl"), s.Text) {
		t.Fatal("correction not used")
	}
	// Parenthesized/quoted names and bilingual uncertain details must be hidden
	// while sentence-start negations stay visible with their (?) mark.
	edge := contract.WorkerSegment{
		Track: "remote",
		Text:  "Geen (?) afspraak met (Janssen (?)) of \"Pieter (?)\" op Thursday (?) voor fifteen (?) euro. Niet (?) 50 (?) euro.",
	}
	gotEdge := formatSegmentLine(edge, "nl")
	wantEdge := "[00:00] Andere partij: Geen (?) afspraak met ([?]) of \"[?]\" op [?] voor [?] euro. Niet (?) [?] euro."
	if gotEdge != wantEdge {
		t.Fatalf("edge masking =\n  %q\nwant\n  %q", gotEdge, wantEdge)
	}
}

func TestChunkBudgetAccountsForShortTurnsAndReserve(t *testing.T) {
	if got := (&llamaSummarizer{CtxSize: 8192}).chunkBudgetChars(summaryShort); got != 13184 {
		t.Fatalf("CtxSize=8192 budget = %d, want 13184", got)
	}
	if got := (&llamaSummarizer{CtxSize: 2048}).chunkBudgetChars(summaryShort); got != 896 {
		t.Fatalf("CtxSize=2048 budget = %d, want 896", got)
	}
	if got := (&llamaSummarizer{CtxSize: 8192, MaxTokens: 1024}).chunkBudgetChars(summaryShort); got != 12160 {
		t.Fatalf("CtxSize=8192 MaxTokens=1024 budget = %d, want 12160", got)
	}
	if got := (&llamaSummarizer{CtxSize: 8192, MaxChunkChars: 777}).chunkBudgetChars(summaryLong); got != 777 {
		t.Fatalf("MaxChunkChars override = %d, want 777", got)
	}
	// A longer reply leaves less room for the transcript beside it.
	if got := (&llamaSummarizer{CtxSize: 8192}).chunkBudgetChars(summaryMedium); got != 12160 {
		t.Fatalf("medium budget = %d, want 12160", got)
	}
	if got := (&llamaSummarizer{CtxSize: 8192}).chunkBudgetChars(summaryLong); got != 11136 {
		t.Fatalf("long budget = %d, want 11136", got)
	}
}

// speech returns segments with about runes runes of speech in turns of 80.
func speech(runes int) []contract.WorkerSegment {
	var segs []contract.WorkerSegment
	for i := 0; i*80 < runes; i++ {
		tr := contract.WorkerTrackRemote
		if i%2 == 1 {
			tr = contract.WorkerTrackOwner
		}
		segs = append(segs, contract.WorkerSegment{
			Track:   tr,
			StartMS: int64(i * 6000),
			EndMS:   int64(i*6000 + 5000),
			Text:    fmt.Sprintf("Turn %04d: we bespraken de planning, de offerte en wie wat gaat doen voor het project.", i)[:80],
		})
	}
	return segs
}

// A short call keeps a few sentences; longer ones may take paragraphs, up
// to about a page, with room to say them.
func TestSummaryLengthFollowsTheCall(t *testing.T) {
	for _, tc := range []struct {
		runes int
		want  summaryLength
	}{
		{0, summaryShort},
		{3440, summaryShort},
		{3520, summaryMedium},
		{9920, summaryMedium},
		{10000, summaryLong},
		{40000, summaryLong},
	} {
		if got := summaryLengthFor(speech(tc.runes)); got != tc.want {
			t.Errorf("%d runes of speech: length %d, want %d", tc.runes, got, tc.want)
		}
	}
	if got := (&llamaSummarizer{CtxSize: 8192}).summaryLength(speech(40000)); got != summaryLong {
		t.Errorf("default context: length %d, want long", got)
	}
	if got := (&llamaSummarizer{CtxSize: 4096}).summaryLength(speech(40000)); got != summaryShort {
		t.Errorf("small context: length %d, want short", got)
	}
}

// The short summary's prompt is the one the Dutch summary checks ran
// against; longer calls ask for paragraphs before the same labelled lines.
func TestSummaryPromptsByLength(t *testing.T) {
	const shortBefore = `Start with a short, self-contained sentence about the concrete outcome for the call list, ideally under 160 characters. Add only useful context, up to 5 short sentences in total. Skip greetings and filler.
After a blank line, give each distinct actionable or unresolved item on its own labelled line. Omit empty categories, repetitions and any superseded details.
`
	for _, lang := range []string{"nl", "en"} {
		short := buildFinalSystemPrompt(lang, summaryShort)
		if !strings.Contains(short, factualRules+shortBefore) || strings.Contains(short, "paragraph") {
			t.Errorf("%s short prompt changed:\n%s", lang, short)
		}
		medium := buildFinalSystemPrompt(lang, summaryMedium)
		long := buildFinalSystemPrompt(lang, summaryLong)
		for name, p := range map[string]string{"medium": medium, "long": long} {
			if strings.Contains(p, "up to 5 short sentences") || !strings.Contains(p, "ideally under 160 characters, as its own paragraph.") ||
				!strings.Contains(p, "After the paragraphs and a blank line, give each distinct actionable") || !strings.Contains(p, "mention the earlier plan only as changed") ||
				!strings.Contains(p, factualRules) {
				t.Errorf("%s %s prompt:\n%s", lang, name, p)
			}
		}
		if !strings.Contains(medium, "one to three short paragraphs") || !strings.Contains(long, "up to a full page") || !strings.Contains(long, "every topic") {
			t.Errorf("%s medium or long prompt lacks its length", lang)
		}
		if strings.Contains(buildPartSystemPrompt(lang, summaryShort), "every topic") || !strings.Contains(buildPartSystemPrompt(lang, summaryLong), "covering every topic") {
			t.Errorf("%s part prompts", lang)
		}
		if strings.Contains(buildCombineSystemPrompt(lang, summaryShort), "Keep every topic") || !strings.Contains(buildCombineSystemPrompt(lang, summaryLong), "Keep every topic the notes cover.") {
			t.Errorf("%s combine prompts", lang)
		}
	}
	if !strings.Contains(buildFinalSystemPrompt("nl", summaryLong), `"Jouw actie:"`) || strings.Contains(buildFinalSystemPrompt("en", summaryLong), "Jouw actie:") {
		t.Error("labels follow the language")
	}
}

// Each step of a job gets the prompt and token cap of the call's length.
func TestSummaryStepsUseTheCallsLength(t *testing.T) {
	type step struct {
		sys       string
		user      string
		maxTokens int
	}
	run := func(t *testing.T, segs []contract.WorkerSegment) []step {
		t.Helper()
		var steps []step
		l := &llamaSummarizer{PrimaryModelPath: "test", CtxSize: 8192, invoker: func(_ context.Context, _, sys, user string, maxTokens int, _ string, _ int) (string, error) {
			steps = append(steps, step{sys, user, maxTokens})
			if sys == evidencePrompt {
				return "NONE", nil
			}
			return "Het gesprek ging over de planning.\n\nJouw actie: de offerte sturen.", nil
		}}
		if _, _, err := l.Summarize(context.Background(), "nl", contract.DirectionInbound, segs, t.TempDir()); err != nil {
			t.Fatal(err)
		}
		return steps
	}

	short := run(t, speech(800))
	if len(short) != 2 || short[0].maxTokens != 384 || short[1].maxTokens != 512 || !strings.Contains(short[1].sys, "up to 5 short sentences") {
		t.Fatalf("short call steps: %+v", short)
	}
	medium := run(t, speech(5000))
	if len(medium) != 2 || medium[0].maxTokens != 512 || medium[1].maxTokens != 1024 || !strings.Contains(medium[1].sys, "one to three short paragraphs") {
		t.Fatalf("medium call steps: %d", len(medium))
	}

	// A long call is split into parts: evidence and notes per part, then one
	// combined summary of up to a page.
	long := run(t, speech(30000))
	last := long[len(long)-1]
	if !strings.Contains(last.user, "Partial summaries:") || last.maxTokens != 1536 || !strings.Contains(last.sys, "up to a full page") || !strings.Contains(last.sys, "Keep every topic") {
		t.Fatalf("long call's last step: %d tokens, %q", last.maxTokens, last.sys)
	}
	parts := 0
	for _, s := range long[:len(long)-1] {
		if s.maxTokens != 768 {
			t.Fatalf("long call's part step capped at %d tokens", s.maxTokens)
		}
		if s.sys != evidencePrompt {
			parts++
			if !strings.Contains(s.sys, "covering every topic") {
				t.Fatalf("long call's part prompt: %q", s.sys)
			}
		}
	}
	if parts < 2 {
		t.Fatalf("long call made %d part notes, want at least 2", parts)
	}
}

func TestParseContextExceededAndNextBudget(t *testing.T) {
	line := "0.08.052.099 E srv    send_error: task id = 0, error: request (8216 tokens) exceeds the available context size (8192 tokens), try increasing it\n"
	ce, ok := parseContextExceeded(line)
	if !ok || ce.requestTokens != 8216 || ce.ctxTokens != 8192 {
		t.Fatalf("parseContextExceeded = (%+v, %v), want (8216, 8192, true)", ce, ok)
	}

	bare, ok := parseContextExceeded("E srv send_error: (99) prompt exceeds the available context size")
	if !ok || bare.requestTokens != 0 || bare.ctxTokens != 0 {
		t.Fatalf("bare parseContextExceeded = (%+v, %v), want (0, 0, true)", bare, ok)
	}
	if _, ok := parseContextExceeded("warn: nothing wrong here"); ok {
		t.Fatal("unexpected match on unrelated stderr")
	}

	if got := nextChunkBudget(13184, 8192, 1600, ce); got != 9888 {
		t.Fatalf("slight overflow nextChunkBudget = %d, want 9888 (25%% cap)", got)
	}
	if got := nextChunkBudget(13184, 8192, 1600, &contextExceededError{requestTokens: 13200, ctxTokens: 8192}); got != 6584 {
		t.Fatalf("large overflow nextChunkBudget = %d, want 6584", got)
	}
	if got := nextChunkBudget(1000, 8192, 1600, bare); got != 500 {
		t.Fatalf("bare overflow nextChunkBudget = %d, want 500", got)
	}
	if got := nextChunkBudget(minChunkBudgetChars, 8192, 1600, bare); got != 0 {
		t.Fatalf("floor nextChunkBudget = %d, want 0", got)
	}
}

func TestLlamaExitZeroContextOverflowRetriesWithSmallerChunks(t *testing.T) {
	dir := t.TempDir()
	primaryModel := filepath.Join(dir, "gemma-4-31B_q4_0-it.gguf")
	fallbackModel := filepath.Join(dir, "gemma-4-26B_q4_0-it.gguf")
	_ = os.WriteFile(primaryModel, []byte("fake31b"), 0o600)
	_ = os.WriteFile(fallbackModel, []byte("fake26b"), 0o600)

	fakeLlama := filepath.Join(dir, "fake-llama-cli")
	script := `#!/bin/sh
set -eu
prompt=""
out=""
while [ $# -gt 0 ]; do
  case "$1" in
    -f) prompt="$2"; shift 2 ;;
    -o) out="$2"; shift 2 ;;
    *) shift ;;
  esac
done
mode="${FAKE_CTX_MODE:-shrink}"
if [ "$mode" = "gpu_oom_zero" ]; then
  printf 'User:\nhello\n\nAssistant:\n\n' > "$out"
  echo "E srv send_error: ggml_vulkan: failed vk::OutOfDeviceMemory GEHEIME_STDERR_TEKST" >&2
  exit 0
fi
if [ "$mode" = "always" ]; then
  printf 'User:\nhello\n\nAssistant:\n\n' > "$out"
  echo "0.08.052.099 E srv    send_error: task id = 0, error: request (9000 tokens) exceeds the available context size (8192 tokens) GEHEIME_STDERR_TEKST" >&2
  exit 0
fi
size="$(wc -c < "$prompt")"
if [ "$size" -gt 900 ]; then
  printf 'User:\n' > "$out"
  cat "$prompt" >> "$out"
  printf '\n\nAssistant:\n\n\n' >> "$out"
  echo "0.08.052.099 E srv    send_error: task id = 0, error: request (8216 tokens) exceeds the available context size (8192 tokens), GEHEIME_STDERR_TEKST" >&2
  exit 0
fi
if grep -q "Partial summaries:" "$prompt"; then
  printf 'User:\nprompt\n\nAssistant:\nDe afspraak staat voor morgen.\n' > "$out"
else
  printf 'User:\nprompt\n\nAssistant:\nKorte notitie.\n' > "$out"
fi
exit 0
`
	if err := os.WriteFile(fakeLlama, []byte(script), 0o755); err != nil {
		t.Fatal(err)
	}

	var segs []contract.WorkerSegment
	for i := 0; i < 18; i++ {
		segs = append(segs, contract.WorkerSegment{
			Track:   contract.WorkerTrackRemote,
			StartMS: int64(i * 5000),
			EndMS:   int64(i*5000 + 3000),
			Text:    fmt.Sprintf("GEHEIM_WOORD zin nummer %02d over de planning van morgen.", i+1),
		})
	}

	var logs bytes.Buffer
	l := &llamaSummarizer{
		BinPath:           fakeLlama,
		PrimaryModelPath:  primaryModel,
		FallbackModelPath: fallbackModel,
		Threads:           2,
		CtxSize:           8192,
		MaxChunkChars:     1400,
		Timeout:           10 * time.Second,
		Log:               newLogger(&logs),
	}
	jobDir := filepath.Join(dir, "job")
	_ = os.MkdirAll(jobDir, 0o700)

	summary, model, err := l.Summarize(context.Background(), "nl", contract.DirectionOutbound, segs, jobDir)
	if err != nil {
		t.Fatalf("Summarize failed after shrink: %v", err)
	}
	if model != "gemma-4-31B_q4_0-it" {
		t.Fatalf("model = %q, want primary 31B model after shrinking budget", model)
	}
	if summary != "De afspraak staat voor morgen." {
		t.Fatalf("summary = %q", summary)
	}
	logText := logs.String()
	for _, want := range []string{"request_tokens=8216", "ctx_tokens=8192", "retrying with smaller chunks"} {
		if !strings.Contains(logText, want) {
			t.Errorf("logs missing %q:\n%s", want, logText)
		}
	}
	for _, forbidden := range []string{"GEHEIME_STDERR_TEKST", "GEHEIM_WOORD"} {
		if strings.Contains(logText, forbidden) {
			t.Errorf("logs leaked %q:\n%s", forbidden, logText)
		}
	}

	t.Run("stops after max shrink attempts", func(t *testing.T) {
		t.Setenv("FAKE_CTX_MODE", "always")
		l.FallbackModelPath = ""
		_, _, err := l.Summarize(context.Background(), "nl", contract.DirectionOutbound, segs[:1], jobDir)
		if err == nil {
			t.Fatal("expected error")
		}
		if failReasonOf(err) != contract.WorkerFailSummarizeFailed {
			t.Fatalf("reason = %q, want summarize_failed", failReasonOf(err))
		}
		if !strings.Contains(safeErrorText(err), "prompt exceeds context size (9000 > 8192 tokens)") {
			t.Fatalf("safeErrorText = %q", safeErrorText(err))
		}
	})

	t.Run("exit zero gpu error classifies as gpu_unavailable", func(t *testing.T) {
		t.Setenv("FAKE_CTX_MODE", "gpu_oom_zero")
		l.FallbackModelPath = ""
		_, _, err := l.Summarize(context.Background(), "nl", contract.DirectionOutbound, segs[:1], jobDir)
		if err == nil {
			t.Fatal("expected error")
		}
		if failReasonOf(err) != contract.WorkerFailGPUUnavailable {
			t.Fatalf("reason = %q, want gpu_unavailable", failReasonOf(err))
		}
	})
}
