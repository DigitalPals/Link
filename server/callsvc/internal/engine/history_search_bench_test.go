package engine

import (
	"context"
	"fmt"
	"io"
	"log/slog"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/push"
	"github.com/DigitalPals/link/server/callsvc/internal/sipconf"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

type historySearchCorpus struct {
	dir        string
	stateDir   string
	baseNow    time.Time
	count      int
	fileCount  int
	diskBytes  int64
	totalSegs  int
	freqWant   int
	lateWant   int
	diacritCnt int
}

var benchTranscriptTemplates = []string{
	"Goedemiddag, ik bel even terug over het pakketje dat voor dinsdag gepland stond bij de receptie.",
	"Ja helemaal goed, we hebben het adres gecontroleerd en de bezorger belt een kwartier van tevoren.",
	"Kunt u ook nog even kijken naar de factuur van november? Daar stond een extra regel op voor de koerier.",
	"Ik zie het hier staan op mijn scherm, dat was de nabestelling voor het kantoor in Utrecht.",
	"Prima, dan stuur ik vanmiddag nog een kort berichtje met het bijgewerkte overzicht naar de administratie.",
	"Heeft u toevallig ook al iets gehoord van de monteur over de aansluiting op de tweede verdieping?",
	"Hij belde gisteren rond vier uur dat de onderdelen binnen zijn en dat hij donderdagochtend langskomt.",
	"Dat komt goed uit, want vrijdag zitten we de hele dag in overleg met de coördinator van het project.",
	"Zal ik Zoë en de receptie alvast laten weten dat de sleutel bij de balie klaarligt vanaf half negen?",
	"Ja graag, en geef ook even door dat de patiënt gegevens apart in de afgesloten map bewaard worden.",
	"We bespraken nog één punt uit de enquête van vorige maand over de bereikbaarheid tijdens de lunchpauze.",
	"Volgens de planning lukt het om de nieuwe spullen volgende week dinsdag zonder vertraging op te halen.",
	"Goed om te horen, ik zet het meteen in de agenda zodat niemand de tweede bespreking vergeet.",
	"Mocht er nog iets veranderen in de tijd of locatie, stuur dan gerust even een berichtje via Link.",
	"Heel erg bedankt voor het meedenken en het snelle uitzoeken, ik spreek u later deze week weer.",
	"Graag gedaan, nog een fijne middag verder en succes met de voorbereidingen voor morgenochtend.",
}

var benchRepeatNoMatchQueries = []string{
	"kwantumfietsenstalling",
	"ruimtevaartverzekering",
	"onderzeebootonderhoud",
	"bergbeklimmersvereniging",
	"schaaktoernooicommissie",
	"zonnepaneleninstallatie",
	"sterrenwachtbibliotheek",
	"museumjaarkaartverlenging",
}

func buildHistorySearchCorpus(tb testing.TB, count int) *historySearchCorpus {
	tb.Helper()
	dir := tb.TempDir()
	stateDir := filepath.Join(dir, "state")
	fs, st, err := store.Open(stateDir)
	if err != nil {
		tb.Fatal(err)
	}
	files, err := fs.Transcripts()
	if err != nil {
		tb.Fatal(err)
	}
	baseNow := time.Date(2026, 12, 16, 12, 0, 0, 0, time.UTC)
	dev1 := contract.DeviceID("10000000-0000-4000-8000-000000000001")

	corpus := &historySearchCorpus{
		dir:      dir,
		stateDir: stateDir,
		baseNow:  baseNow,
		count:    count,
	}

	// Build count fictional calls, newest first (i = 0 is newest, i = count-1 is oldest).
	// Summaries deliberately omit the benchmark query words so matching exercises the transcript files.
	st.History = make([]*store.HistoryRecord, 0, count)
	for i := 0; i < count; i++ {
		cid := contract.CallID(fmt.Sprintf("70000000-0000-4000-8000-%012d", count-i))
		started := baseNow.Add(-time.Duration(i+1) * time.Hour)
		answered := started.Add(4 * time.Second)
		ended := started.Add(4 * time.Minute)

		rec := &store.HistoryRecord{
			CallID:     cid,
			Direction:  contract.DirectionInbound,
			EndReason:  contract.EndCompleted,
			Remote:     contract.RemoteParty{Number: "+31612345678", Presentation: contract.PresentationAllowed},
			Devices:    map[contract.DeviceID]contract.DeviceCallState{dev1: contract.DeviceAnswered},
			HandledBy:  &contract.HandledBy{DeviceID: dev1, Name: "Test Phone"},
			StartedAt:  started,
			AnsweredAt: &answered,
			EndedAt:    ended,
		}

		switch {
		case i%20 == 19 && i < count-3:
			// Unrecorded call without transcript.
			st.History = append(st.History, rec)
			continue
		case i%20 == 18 && i < count-3:
			// Failed transcript (not searched).
			rec.Transcript = contract.TranscriptFailed
			st.History = append(st.History, rec)
			continue
		case i%20 == 7 && i < count-3:
			// Assistant took a message, ready transcript with AssistantPart.
			rec.AnsweredAt = nil
			rec.EndReason = contract.EndAssistant
			rec.Transcript = contract.TranscriptReady
			rec.Assistant = &contract.HistoryAssistant{
				AnsweredAt: started.Add(2 * time.Second),
				Outcome:    contract.AssistantMessageTaken,
				Message: &contract.AssistantMessage{
					CallerName:     fmt.Sprintf("Beller %d", i),
					Reason:         "Belde terug over het wekelijkse overzicht en de sleutels.",
					CallbackNumber: "+31612345678",
				},
			}
			segs := makeBenchSegments(i, 12, true, false, false)
			tr := &store.TranscriptRecord{
				TranscriptResponse: contract.TranscriptResponse{
					CallID:   cid,
					State:    contract.TranscriptReady,
					Language: "nl",
					Segments: segs,
				},
				Models:        contract.WorkerModels{STT: "openai-live"},
				AssistantPart: segs,
			}
			if err := files.Write(tr); err != nil {
				tb.Fatal(err)
			}
			corpus.fileCount++
			corpus.totalSegs += len(segs)
			st.History = append(st.History, rec)
			continue
		case i%20 == 17 && i < count-3:
			// Put-through call still pending worker transcription, with assistant part on disk.
			rec.Transcript = contract.TranscriptPending
			rec.Assistant = &contract.HistoryAssistant{
				AnsweredAt: started.Add(2 * time.Second),
				Outcome:    contract.AssistantPutThrough,
			}
			segs := makeBenchSegments(i, 10, true, false, false)
			tr := &store.TranscriptRecord{
				TranscriptResponse: contract.TranscriptResponse{
					CallID:   cid,
					State:    contract.TranscriptReady,
					Language: "nl",
					Segments: segs,
				},
				Models:        contract.WorkerModels{STT: "openai-live"},
				AssistantPart: segs,
			}
			if err := files.Write(tr); err != nil {
				tb.Fatal(err)
			}
			jobID := contract.JobID(fmt.Sprintf("71000000-0000-4000-8000-%012d", count-i))
			st.TranscriptJobs[jobID] = &store.TranscriptJob{
				ID:            jobID,
				CallID:        cid,
				Direction:     contract.DirectionInbound,
				DurationS:     180,
				RecordedAt:    started,
				QueuedAt:      ended,
				AssistantPart: true,
			}
			corpus.fileCount++
			corpus.totalSegs += len(segs)
			st.History = append(st.History, rec)
			continue
		}

		// Standard ready transcript with varied realistic call length.
		segCount := 48
		if i%10 == 0 {
			segCount = 180
		} else if i%3 == 0 {
			segCount = 90
		}
		isFreq := i%4 == 0
		isLate := i >= count-3
		segs := makeBenchSegments(i, segCount, false, isFreq, isLate)
		if isFreq {
			corpus.freqWant++
		}
		if isLate {
			corpus.lateWant++
			corpus.diacritCnt++
		}
		summary := fmt.Sprintf("Gesprek #%d over planning, bezorging en afstemming voor de komende week. Deelnemers spreken af om de details per bericht door te geven zodra het rooster definitief is.", i)
		rec.Transcript = contract.TranscriptReady
		rec.Summary = contract.ShortSummary(summary)
		tr := &store.TranscriptRecord{
			TranscriptResponse: contract.TranscriptResponse{
				CallID:   cid,
				State:    contract.TranscriptReady,
				Language: "nl",
				Summary:  summary,
				Segments: segs,
			},
			Models: contract.WorkerModels{STT: "whisper-large-v3", LLM: "gemma-4-31b"},
		}
		if err := files.Write(tr); err != nil {
			tb.Fatal(err)
		}
		corpus.fileCount++
		corpus.totalSegs += len(segs)
		st.History = append(st.History, rec)
	}

	if err := fs.Save(st); err != nil {
		tb.Fatal(err)
	}

	tdir := filepath.Join(stateDir, "transcripts")
	if entries, err := os.ReadDir(tdir); err == nil {
		for _, de := range entries {
			if info, err := de.Info(); err == nil && !info.IsDir() {
				corpus.diskBytes += info.Size()
			}
		}
	}
	return corpus
}

func makeBenchSegments(callIdx, segCount int, assistant, freqMatch, lateMatch bool) []contract.TranscriptSegment {
	segs := make([]contract.TranscriptSegment, segCount)
	nTpl := len(benchTranscriptTemplates)
	for j := 0; j < segCount; j++ {
		spk := contract.SpeakerRemote
		if j%2 == 1 {
			if assistant {
				spk = contract.SpeakerAssistant
			} else {
				spk = contract.SpeakerOwner
			}
		}
		text := benchTranscriptTemplates[(callIdx+j)%nTpl]
		// Place benchmark targets late inside the transcript so segment scanning is exercised too.
		if freqMatch && j == (segCount*3)/4 {
			text = fmt.Sprintf("Kunt u de leverdatum voor bestelling %d morgen even bevestigen per telefoon?", callIdx)
		}
		if lateMatch && j == segCount-2 {
			text = fmt.Sprintf("Na het Cafébezoek bespreken we nog het tandartsbezoek van volgende donderdag (%d).", callIdx)
		}
		segs[j] = contract.TranscriptSegment{
			Speaker: spk,
			StartMS: int64(j * 4500),
			EndMS:   int64(j*4500 + 3800),
			Text:    text,
		}
	}
	return segs
}

func openHistorySearchEngine(tb testing.TB, corpus *historySearchCorpus) *Engine {
	tb.Helper()
	fs, st, err := store.Open(corpus.stateDir)
	if err != nil {
		tb.Fatal(err)
	}
	now := corpus.baseNow
	eng := New(Config{
		Version:    "bench",
		APIBaseURL: "https://10.42.0.40:8443",
		SPKIPin:    strings.Repeat("B", 43),
		Now:        func() time.Time { return now },
		Logger:     slog.New(slog.NewTextHandler(io.Discard, nil)),
	}, fs, st, newFakeARI(), nil,
		&sipconf.Writer{Path: filepath.Join(corpus.dir, "mobile_endpoints.conf")},
		push.WithBackoff([]time.Duration{time.Millisecond}),
	)
	return eng
}

func heapAllocAfterGC() uint64 {
	runtime.GC()
	runtime.GC()
	var ms runtime.MemStats
	runtime.ReadMemStats(&ms)
	return ms.HeapAlloc
}

func BenchmarkHistorySearch(b *testing.B) {
	ctx := context.Background()
	for _, count := range []int{100, contract.MaxHistoryEntries} {
		b.Run(fmt.Sprintf("Calls%d", count), func(b *testing.B) {
			corpus := buildHistorySearchCorpus(b, count)
			b.Logf("corpus: calls=%d files=%d segs=%d disk_bytes=%d fs=%s freq_matches=%d late_matches=%d",
				corpus.count, corpus.fileCount, corpus.totalSegs, corpus.diskBytes,
				engineBenchFSType(corpus.stateDir), corpus.freqWant, corpus.lateWant)

			// 1. Cold first search on a freshly started engine (no warm in-process state).
			b.Run("Cold_NoMatch", func(b *testing.B) {
				b.ReportAllocs()
				b.ResetTimer()
				for i := 0; i < b.N; i++ {
					b.StopTimer()
					eng := openHistorySearchEngine(b, corpus)
					b.StartTimer()
					resp, apiErr := eng.SearchHistory(ctx, "", contract.HistorySearchRequest{Query: "kwantumfietsenstalling"})
					b.StopTimer()
					eng.Close()
					if apiErr != nil || len(resp.Entries) != 0 || resp.NextBefore != "" {
						b.Fatalf("unexpected resp: entries=%d next=%q err=%v", len(resp.Entries), resp.NextBefore, apiErr)
					}
					b.StartTimer()
				}
			})

			b.Run("Cold_LateMatch", func(b *testing.B) {
				b.ReportAllocs()
				b.ResetTimer()
				for i := 0; i < b.N; i++ {
					b.StopTimer()
					eng := openHistorySearchEngine(b, corpus)
					b.StartTimer()
					resp, apiErr := eng.SearchHistory(ctx, "", contract.HistorySearchRequest{Query: "cafebezoek"})
					b.StopTimer()
					eng.Close()
					if apiErr != nil || len(resp.Entries) != corpus.diacritCnt || resp.NextBefore != "" {
						b.Fatalf("unexpected resp: entries=%d want=%d next=%q err=%v", len(resp.Entries), corpus.diacritCnt, resp.NextBefore, apiErr)
					}
					b.StartTimer()
				}
			})

			b.Run("Cold_FrequentMatch_Page1", func(b *testing.B) {
				wantLen := min(corpus.freqWant, contract.DefaultHistoryLimit)
				wantMore := corpus.freqWant > contract.DefaultHistoryLimit
				b.ReportAllocs()
				b.ResetTimer()
				for i := 0; i < b.N; i++ {
					b.StopTimer()
					eng := openHistorySearchEngine(b, corpus)
					b.StartTimer()
					resp, apiErr := eng.SearchHistory(ctx, "", contract.HistorySearchRequest{Query: "leverdatum"})
					b.StopTimer()
					eng.Close()
					if apiErr != nil || len(resp.Entries) != wantLen || (resp.NextBefore != "") != wantMore {
						b.Fatalf("unexpected resp: entries=%d want=%d next=%q err=%v", len(resp.Entries), wantLen, resp.NextBefore, apiErr)
					}
					b.StartTimer()
				}
			})

			// 2. Warm / repeated searches on a running engine (cycling distinct queries,
			//    late matches, frequent matches, and full multi-page traversal).
			eng := openHistorySearchEngine(b, corpus)
			b.Cleanup(func() { eng.Close() })

			// Measure live heap before vs after warming the engine with a full scan.
			heapBefore := heapAllocAfterGC()
			if resp, apiErr := eng.SearchHistory(ctx, "", contract.HistorySearchRequest{Query: "kwantumfietsenstalling"}); apiErr != nil || len(resp.Entries) != 0 {
				b.Fatalf("warmup failed: entries=%d err=%v", len(resp.Entries), apiErr)
			}
			heapAfter := heapAllocAfterGC()
			var retained uint64
			if heapAfter > heapBefore {
				retained = heapAfter - heapBefore
			}
			b.Logf("warm heap delta after full scan (%d calls): before=%d after=%d retained=%d bytes",
				count, heapBefore, heapAfter, retained)

			b.Run("Repeat_NoMatch_DistinctQueries", func(b *testing.B) {
				b.ReportAllocs()
				b.ResetTimer()
				for i := 0; i < b.N; i++ {
					q := benchRepeatNoMatchQueries[i%len(benchRepeatNoMatchQueries)]
					resp, apiErr := eng.SearchHistory(ctx, "", contract.HistorySearchRequest{Query: q})
					if apiErr != nil || len(resp.Entries) != 0 || resp.NextBefore != "" {
						b.Fatalf("unexpected resp for %q: entries=%d next=%q err=%v", q, len(resp.Entries), resp.NextBefore, apiErr)
					}
				}
				b.ReportMetric(float64(retained), "retained_B")
			})

			b.Run("Repeat_FrequentMatch_Page1", func(b *testing.B) {
				wantLen := min(corpus.freqWant, contract.DefaultHistoryLimit)
				wantMore := corpus.freqWant > contract.DefaultHistoryLimit
				b.ReportAllocs()
				b.ResetTimer()
				for i := 0; i < b.N; i++ {
					resp, apiErr := eng.SearchHistory(ctx, "", contract.HistorySearchRequest{Query: "leverdatum"})
					if apiErr != nil || len(resp.Entries) != wantLen || (resp.NextBefore != "") != wantMore {
						b.Fatalf("unexpected resp: entries=%d want=%d next=%q err=%v", len(resp.Entries), wantLen, resp.NextBefore, apiErr)
					}
				}
			})

			b.Run("Repeat_LateMatch_Diacritic", func(b *testing.B) {
				b.ReportAllocs()
				b.ResetTimer()
				for i := 0; i < b.N; i++ {
					resp, apiErr := eng.SearchHistory(ctx, "", contract.HistorySearchRequest{Query: "cafebezoek"})
					if apiErr != nil || len(resp.Entries) != corpus.diacritCnt || resp.NextBefore != "" {
						b.Fatalf("unexpected resp: entries=%d want=%d next=%q err=%v", len(resp.Entries), corpus.diacritCnt, resp.NextBefore, apiErr)
					}
				}
			})

			b.Run("Paging_AllFrequentMatches", func(b *testing.B) {
				b.ReportAllocs()
				b.ResetTimer()
				var totalPages int
				for i := 0; i < b.N; i++ {
					before := ""
					got := 0
					for {
						req := contract.HistorySearchRequest{Query: "leverdatum"}
						if before != "" {
							req.Before = &before
						}
						resp, apiErr := eng.SearchHistory(ctx, "", req)
						if apiErr != nil {
							b.Fatal(apiErr)
						}
						totalPages++
						got += len(resp.Entries)
						if resp.NextBefore == "" {
							break
						}
						before = resp.NextBefore
					}
					if got != corpus.freqWant {
						b.Fatalf("paged total=%d want=%d", got, corpus.freqWant)
					}
				}
				b.ReportMetric(float64(totalPages)/float64(b.N), "pages/op")
			})

			b.Run("Cold_Paging_AllFrequentMatches", func(b *testing.B) {
				b.ReportAllocs()
				b.ResetTimer()
				var totalPages int
				for i := 0; i < b.N; i++ {
					b.StopTimer()
					coldEng := openHistorySearchEngine(b, corpus)
					b.StartTimer()
					before := ""
					got := 0
					for {
						req := contract.HistorySearchRequest{Query: "leverdatum"}
						if before != "" {
							req.Before = &before
						}
						resp, apiErr := coldEng.SearchHistory(ctx, "", req)
						if apiErr != nil {
							b.StopTimer()
							coldEng.Close()
							b.Fatal(apiErr)
						}
						totalPages++
						got += len(resp.Entries)
						if resp.NextBefore == "" {
							break
						}
						before = resp.NextBefore
					}
					b.StopTimer()
					coldEng.Close()
					if got != corpus.freqWant {
						b.Fatalf("paged total=%d want=%d", got, corpus.freqWant)
					}
					b.StartTimer()
				}
				b.ReportMetric(float64(totalPages)/float64(b.N), "pages/op")
			})
		})
	}
}
