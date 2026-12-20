package store

import (
	"encoding/json"
	"errors"
	"fmt"
	"math"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"testing"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

func collectScannedFields(id contract.CallID, data []byte, buf *TranscriptSearchBuf) ([]string, error) {
	var fields []string
	reset := func() { fields = fields[:0] }
	_, err := ScanTranscriptJSON(id, data, buf, reset, func(text []byte) bool {
		fields = append(fields, string(text))
		return false
	})
	return fields, err
}

func extractRecordFields(rec *TranscriptRecord) []string {
	var fields []string
	if rec.Summary != "" {
		fields = append(fields, rec.Summary)
	}
	for _, s := range rec.Segments {
		if s.Text != "" {
			fields = append(fields, s.Text)
		}
	}
	for _, s := range rec.AssistantPart {
		if s.Text != "" {
			fields = append(fields, s.Text)
		}
	}
	return fields
}

func readFieldsViaRead(t *TranscriptFiles, id contract.CallID) ([]string, error) {
	rec, err := t.Read(id)
	if err != nil {
		return nil, err
	}
	return extractRecordFields(rec), nil
}

func assertZeroed(t *testing.T, name string, b []byte) {
	t.Helper()
	for i, c := range b {
		if c != 0 {
			t.Fatalf("%s not zeroed at byte %d (got 0x%02x)", name, i, c)
		}
	}
}

func TestTranscriptReadRawAndScanParity(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "state")
	fs, _, err := Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	diskFiles, err := fs.Transcripts()
	if err != nil {
		t.Fatal(err)
	}

	// Build three transcripts: small (with escapes & Unicode), large (>64 KiB)
	// to exercise ReadRaw buffer growth and reuse, and empty segments.
	largeSegs := make([]contract.TranscriptSegment, 450)
	for i := range largeSegs {
		largeSegs[i] = contract.TranscriptSegment{
			Speaker: contract.SpeakerRemote,
			StartMS: int64(i * 1000),
			EndMS:   int64(i*1000 + 800),
			Text:    fmt.Sprintf("Segment %03d met een langere zin over de bezorging bij het Café en de patiënt (%s).", i, strings.Repeat("tekst ", 20)),
		}
	}
	testCallC := contract.CallID("8b4e2d10-5c3f-4a29-9d4e-02b1f6c73e22")
	records := []*TranscriptRecord{
		{
			TranscriptResponse: contract.TranscriptResponse{
				CallID:   testCallA,
				State:    contract.TranscriptReady,
				Language: "nl",
				Summary:  "Regel 1 met \"aanhalingstekens\" en \\ backslash.\nRegel 2 met \t tab & café.",
				Segments: []contract.TranscriptSegment{
					{Speaker: contract.SpeakerRemote, StartMS: 0, EndMS: 900, Text: "Hallo Zoë, heb je <tijd> om 14:00?"},
					{Speaker: contract.SpeakerOwner, StartMS: 1000, EndMS: 2100, Text: "Ja, met backslash \\ en quote \"ok\" en slash /."},
				},
			},
			Models: contract.WorkerModels{STT: "whisper-large-v3", LLM: "gemma-4-31b"},
			AssistantPart: []contract.TranscriptSegment{
				{Speaker: contract.SpeakerAssistant, StartMS: 0, EndMS: 500, Text: "Goedendag, waarmee kan ik helpen?"},
			},
		},
		{
			TranscriptResponse: contract.TranscriptResponse{
				CallID:   testCallB,
				State:    contract.TranscriptReady,
				Language: "nl",
				Summary:  "Groot gesprek om buffergroei te testen.",
				Segments: largeSegs,
			},
			Models: contract.WorkerModels{STT: "whisper-large-v3", LLM: "gemma-4-31b"},
		},
		{
			TranscriptResponse: contract.TranscriptResponse{
				CallID:   testCallC,
				State:    contract.TranscriptReady,
				Language: "en",
				Segments: []contract.TranscriptSegment{},
			},
			Models: contract.WorkerModels{STT: "whisper-large-v3"},
		},
	}

	for _, tf := range []*TranscriptFiles{diskFiles, MemoryTranscripts()} {
		var buf TranscriptSearchBuf
		if _, err := tf.ReadRaw(testCallA, &buf); !errors.Is(err, ErrNoTranscript) {
			t.Fatalf("missing ReadRaw: got %v, want ErrNoTranscript", err)
		}
		if _, err := tf.ReadRaw("not-a-uuid", &buf); !errors.Is(err, ErrNoTranscript) {
			t.Fatalf("invalid id ReadRaw: got %v, want ErrNoTranscript", err)
		}
		for _, rec := range records {
			if err := tf.Write(rec); err != nil {
				t.Fatal(err)
			}
		}
		// Read small -> large -> small -> empty reusing the same buffer.
		for _, id := range []contract.CallID{testCallA, testCallB, testCallA, testCallC} {
			want, err := readFieldsViaRead(tf, id)
			if err != nil {
				t.Fatalf("Read(%s): %v", id, err)
			}
			raw, err := tf.ReadRaw(id, &buf)
			if err != nil {
				t.Fatalf("ReadRaw(%s): %v", id, err)
			}
			got, err := collectScannedFields(id, raw, &buf)
			if err != nil {
				t.Fatalf("ScanTranscriptJSON(%s): %v", id, err)
			}
			if !slices.Equal(got, want) {
				t.Fatalf("fields mismatch for %s:\ngot:  %q\nwant: %q", id, got, want)
			}
		}
		buf.Clear()
		if buf.raw != nil || buf.unesc != nil {
			t.Fatal("Clear did not release scratch buffers")
		}
	}
}

func TestCanonicalFastPathCoverage(t *testing.T) {
	// Every canonical shape emitted by TranscriptFiles.Write without \uXXXX
	// escapes should take the fast path without falling back to encoding/json.
	cases := []struct {
		name         string
		rec          *TranscriptRecord
		wantFastPath bool
	}{
		{
			name: "minimal empty transcript",
			rec: &TranscriptRecord{
				TranscriptResponse: contract.TranscriptResponse{
					CallID:   testCallA,
					State:    contract.TranscriptReady,
					Segments: []contract.TranscriptSegment{},
				},
				Models: contract.WorkerModels{STT: "whisper-large-v3"},
			},
			wantFastPath: true,
		},
		{
			name: "all fields populated with escapes and UTF-8",
			rec: &TranscriptRecord{
				TranscriptResponse: contract.TranscriptResponse{
					Editable:       true,
					SummaryPending: true,
					CallID:         testCallA,
					State:          contract.TranscriptReady,
					Language:       "nl",
					Summary:        "Regel 1 met \"aanhalingstekens\" en \\ backslash.\nRegel 2 met \t tab en Café.",
					Segments: []contract.TranscriptSegment{
						{Speaker: contract.SpeakerRemote, StartMS: 0, EndMS: 900, Text: "Hallo Zoë, over het café."},
						{Speaker: contract.SpeakerOwner, StartMS: 1000, EndMS: 2500, Text: "Ja, met \"quotes\" en \\ slash /."},
					},
				},
				Models: contract.WorkerModels{STT: "whisper-large-v3", LLM: "gemma-4-31b"},
				AssistantPart: []contract.TranscriptSegment{
					{Speaker: contract.SpeakerAssistant, StartMS: 0, EndMS: 500, Text: "Goedendag, waarmee kan ik helpen?"},
				},
			},
			wantFastPath: true,
		},
		{
			name: "html-escaped ampersand falls back cleanly",
			rec: &TranscriptRecord{
				TranscriptResponse: contract.TranscriptResponse{
					CallID:   testCallA,
					State:    contract.TranscriptReady,
					Language: "nl",
					Summary:  "A & B",
					Segments: []contract.TranscriptSegment{},
				},
				Models: contract.WorkerModels{STT: "whisper-large-v3", LLM: "gemma-4-31b"},
			},
			wantFastPath: false,
		},
	}

	var buf TranscriptSearchBuf
	defer buf.Clear()
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			data, err := json.Marshal(tc.rec)
			if err != nil {
				t.Fatal(err)
			}
			data = append(data, '\n')
			var fastFields []string
			sc := canonicalTranscriptScanner{
				id:   string(tc.rec.CallID),
				data: data,
				buf:  &buf,
				fn: func(text []byte) bool {
					fastFields = append(fastFields, string(text))
					return false
				},
			}
			_, fastOK := sc.scan()
			if fastOK != tc.wantFastPath {
				t.Fatalf("canonical fast path ok=%v, want %v for %s", fastOK, tc.wantFastPath, data)
			}
			got, err := collectScannedFields(tc.rec.CallID, data, &buf)
			if err != nil {
				t.Fatalf("ScanTranscriptJSON failed: %v", err)
			}
			want := extractRecordFields(tc.rec)
			if !slices.Equal(got, want) {
				t.Fatalf("fields mismatch:\ngot:  %q\nwant: %q", got, want)
			}
		})
	}
}

func TestScanTranscriptJSONParityWithRead(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "state")
	fs, _, err := Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	diskFiles, err := fs.Transcripts()
	if err != nil {
		t.Fatal(err)
	}
	rawPath := filepath.Join(dir, "transcripts", string(testCallA)+".json")
	id := string(testCallA)

	// Parity matrix: for every raw document, ScanTranscriptJSON must agree with
	// TranscriptFiles.Read on accept/reject AND exact decoded fields, and must
	// never report matched=true when Read returns an error.
	cases := []struct {
		name        string
		raw         []byte
		wantReadErr bool
		wantNeedle  bool
	}{
		// --- Valid documents (canonical and non-canonical) ---
		{
			name: "pretty printed with unicode escapes and surrogate pair",
			raw: []byte(`{
				"models": {"stt": "w", "llm": "g", "extra": [true, false, null, -0, 1.25e-3, {"nested": "ok"}]},
				"summary": "Caf\u00e9 \uD83D\uDE00 \"quoted\" \b\f\r\n\t\/\\ needle",
				"segments": [
					null,
					{"speaker": "remote", "start_ms": 0, "end_ms": 1000, "text": "lone surrogate \uD800 end"},
					{"speaker": "owner", "start_ms": 1000, "end_ms": 2000, "text": null}
				],
				"assistant_part": null,
				"call_id": "` + id + `"
			}`),
			wantNeedle: true,
		},
		{
			name:       "ASCII case-insensitive keys and escaped call_id key",
			raw:        []byte(`{"\u0063all_id":"` + id + `","SUMMARY":"Hoofd needle","SEGMENTS":[{"TEXT":"Eerste"}],"Assistant_Part":[{"Text":"Tweede"}]}`),
			wantNeedle: true,
		},
		{
			name:       "Unicode case-insensitive summary key (long s U+017F)",
			raw:        []byte(`{"call_id":"` + id + `","ſummary":"needle"}`),
			wantNeedle: true,
		},
		{
			name:       "Unicode escaped case-insensitive summary key (\\u017f)",
			raw:        []byte(`{"call_id":"` + id + `","\u017fummary":"needle"}`),
			wantNeedle: true,
		},
		{
			name:       "Unicode case-insensitive segments and assistant_part keys",
			raw:        []byte(`{"call_id":"` + id + `","ſegments":[{"ſpeaker":"remote","ſtart_ms":0,"end_ms":10,"text":"eerste"}],"aſſiſtant_part":[{"text":"needle"}]}`),
			wantNeedle: true,
		},
		{
			name:       "Unicode case-insensitive duplicate summary key",
			raw:        []byte(`{"call_id":"` + id + `","summary":"needle","ſummary":"replacement"}`),
			wantNeedle: false,
		},
		{
			name:       "duplicate top-level summary keeps last non-null value",
			raw:        []byte(`{"call_id":"` + id + `","summary":"needle","segments":[],"summary":"fresh-second"}`),
			wantNeedle: false,
		},
		{
			name:       "duplicate summary with trailing null preserves earlier string",
			raw:        []byte(`{"call_id":"` + id + `","summary":"needle","summary":null}`),
			wantNeedle: true,
		},
		{
			name:       "duplicate segment text with trailing null preserves earlier string",
			raw:        []byte(`{"call_id":"` + id + `","segments":[{"text":"needle","text":null}]}`),
			wantNeedle: true,
		},
		{
			name:       "duplicate segment text overridden by later string",
			raw:        []byte(`{"call_id":"` + id + `","segments":[{"text":"needle","text":"fresh-seg"}]}`),
			wantNeedle: false,
		},
		{
			name:       "duplicate segments array overridden by later array",
			raw:        []byte(`{"call_id":"` + id + `","segments":[{"text":"needle"}],"segments":[{"text":"new-list"}]}`),
			wantNeedle: false,
		},
		{
			name:       "duplicate segments array cleared by trailing null",
			raw:        []byte(`{"call_id":"` + id + `","segments":[{"text":"needle"}],"segments":null}`),
			wantNeedle: false,
		},
		{
			name:       "duplicate assistant_part cleared by trailing null",
			raw:        []byte(`{"call_id":"` + id + `","assistant_part":[{"text":"needle"}],"assistant_part":null}`),
			wantNeedle: false,
		},
		{
			name:       "duplicate call_id with trailing null preserves valid id",
			raw:        []byte(`{"call_id":"` + id + `","call_id":null,"summary":"needle"}`),
			wantNeedle: true,
		},
		{
			name:       "duplicate call_id overridden to valid id",
			raw:        []byte(`{"call_id":"` + string(testCallB) + `","call_id":"` + id + `","summary":"needle"}`),
			wantNeedle: true,
		},
		{
			name:       "empty summary and null segments",
			raw:        []byte(`{"call_id":"` + id + `","summary":null,"segments":null,"assistant_part":[]}`),
			wantNeedle: false,
		},
		{
			name:       "canonical shape with raw invalid UTF-8 in summary",
			raw:        []byte("{\"call_id\":\"" + id + "\",\"state\":\"ready\",\"summary\":\"caf\xff needle\",\"segments\":[],\"models\":{\"stt\":\"w\"}}\n"),
			wantNeedle: true,
		},
		{
			name:       "canonical shape with raw invalid UTF-8 in unescaped segment text",
			raw:        []byte("{\"call_id\":\"" + id + "\",\"state\":\"ready\",\"segments\":[{\"speaker\":\"remote\",\"start_ms\":0,\"end_ms\":10,\"text\":\"bad\xc3\x28\xe2\x82\xed\xa0\x80 needle\"}],\"models\":{\"stt\":\"w\"}}\n"),
			wantNeedle: true,
		},
		{
			name:       "canonical shape with raw invalid UTF-8 and escape in segment text",
			raw:        []byte("{\"call_id\":\"" + id + "\",\"state\":\"ready\",\"segments\":[{\"speaker\":\"remote\",\"start_ms\":0,\"end_ms\":10,\"text\":\"bad\\\"quote\xff needle\"}],\"models\":{\"stt\":\"w\"}}\n"),
			wantNeedle: true,
		},
		{
			name:       "canonical shape with negative and MaxInt64 timestamps",
			raw:        []byte(fmt.Sprintf(`{"call_id":%q,"state":"ready","segments":[{"speaker":"remote","start_ms":%d,"end_ms":%d,"text":"needle"}],"models":{"stt":"w"}}`, id, math.MinInt64, math.MaxInt64)),
			wantNeedle: true,
		},
		{
			name:       "null models object accepted by Read",
			raw:        []byte(`{"call_id":"` + id + `","state":"ready","summary":"needle","segments":[],"models":null}`),
			wantNeedle: true,
		},

		// --- Regressions and invalid documents Read rejects ---
		{
			name:        "regression: wrong start_ms type in segment (minimal)",
			raw:         []byte(`{"call_id":"` + id + `","segments":[{"text":"needle","start_ms":"oops"}]}`),
			wantReadErr: true,
		},
		{
			name:        "regression: wrong models.stt type (minimal)",
			raw:         []byte(`{"call_id":"` + id + `","summary":"needle","models":{"stt":false}}`),
			wantReadErr: true,
		},
		{
			name:        "regression: canonical order with wrong start_ms type after earlier match",
			raw:         []byte(`{"call_id":"` + id + `","state":"ready","summary":"needle","segments":[{"speaker":"remote","start_ms":"oops","end_ms":100,"text":"ok"}],"models":{"stt":"w"}}`),
			wantReadErr: true,
		},
		{
			name:        "regression: canonical order with wrong models.stt type after earlier match",
			raw:         []byte(`{"call_id":"` + id + `","state":"ready","summary":"needle","segments":[{"speaker":"remote","start_ms":0,"end_ms":100,"text":"ok"}],"models":{"stt":false}}`),
			wantReadErr: true,
		},
		{
			name:        "canonical order with wrong models.llm type after match",
			raw:         []byte(`{"call_id":"` + id + `","state":"ready","summary":"needle","segments":[],"models":{"stt":"w","llm":123}}`),
			wantReadErr: true,
		},
		{
			name:        "canonical order with float start_ms after match",
			raw:         []byte(`{"call_id":"` + id + `","state":"ready","summary":"needle","segments":[{"speaker":"remote","start_ms":1.5,"end_ms":2,"text":"ok"}],"models":{"stt":"w"}}`),
			wantReadErr: true,
		},
		{
			name:        "canonical order with int64 overflow start_ms after match",
			raw:         []byte(`{"call_id":"` + id + `","state":"ready","summary":"needle","segments":[{"speaker":"remote","start_ms":9223372036854775808,"end_ms":2,"text":"ok"}],"models":{"stt":"w"}}`),
			wantReadErr: true,
		},
		{
			name:        "canonical order with wrong end_ms type after match",
			raw:         []byte(`{"call_id":"` + id + `","state":"ready","summary":"needle","segments":[{"speaker":"remote","start_ms":0,"end_ms":"bad","text":"ok"}],"models":{"stt":"w"}}`),
			wantReadErr: true,
		},
		{
			name:        "canonical order with wrong speaker type after match",
			raw:         []byte(`{"call_id":"` + id + `","state":"ready","summary":"needle","segments":[{"speaker":123,"start_ms":0,"end_ms":1,"text":"ok"}],"models":{"stt":"w"}}`),
			wantReadErr: true,
		},
		{
			name:        "canonical order with wrong assistant_part end_ms type after match",
			raw:         []byte(`{"call_id":"` + id + `","state":"ready","summary":"needle","segments":[],"models":{"stt":"w"},"assistant_part":[{"speaker":"assistant","start_ms":0,"end_ms":"bad","text":"ok"}]}`),
			wantReadErr: true,
		},
		{
			name:        "wrong editable type",
			raw:         []byte(`{"editable":"yes","call_id":"` + id + `","state":"ready","summary":"needle","segments":[],"models":{"stt":"w"}}`),
			wantReadErr: true,
		},
		{
			name:        "wrong summary_pending type",
			raw:         []byte(`{"summary_pending":1,"call_id":"` + id + `","state":"ready","summary":"needle","segments":[],"models":{"stt":"w"}}`),
			wantReadErr: true,
		},
		{
			name:        "wrong state type",
			raw:         []byte(`{"call_id":"` + id + `","state":123,"summary":"needle","segments":[],"models":{"stt":"w"}}`),
			wantReadErr: true,
		},
		{
			name:        "wrong language type",
			raw:         []byte(`{"call_id":"` + id + `","state":"ready","language":false,"summary":"needle","segments":[],"models":{"stt":"w"}}`),
			wantReadErr: true,
		},
		{
			name:        "wrong models container type",
			raw:         []byte(`{"call_id":"` + id + `","state":"ready","summary":"needle","segments":[],"models":[]}`),
			wantReadErr: true,
		},
		{
			name:        "Unicode case-folded key with wrong type (\\u017ftart_ms)",
			raw:         []byte(`{"call_id":"` + id + `","segments":[{"\u017ftart_ms":"oops","text":"needle"}]}`),
			wantReadErr: true,
		},
		{
			name:        "Unicode case-folded key with wrong type (models.ſtt)",
			raw:         []byte(`{"call_id":"` + id + `","summary":"needle","models":{"ſtt":false}}`),
			wantReadErr: true,
		},
		{
			name:        "duplicate call_id overridden to wrong id",
			raw:         []byte(`{"call_id":"` + id + `","summary":"needle","call_id":"` + string(testCallB) + `"}`),
			wantReadErr: true,
		},
		{
			name:        "empty",
			raw:         []byte(``),
			wantReadErr: true,
		},
		{
			name:        "top-level null",
			raw:         []byte(`null`),
			wantReadErr: true,
		},
		{
			name:        "top-level array",
			raw:         []byte(`[]`),
			wantReadErr: true,
		},
		{
			name:        "top-level primitive",
			raw:         []byte(`"needle"`),
			wantReadErr: true,
		},
		{
			name:        "missing call_id",
			raw:         []byte(`{"summary":"needle","segments":[]}`),
			wantReadErr: true,
		},
		{
			name:        "wrong call_id before",
			raw:         []byte(`{"call_id":"` + string(testCallB) + `","summary":"needle"}`),
			wantReadErr: true,
		},
		{
			name:        "wrong call_id after match",
			raw:         []byte(`{"summary":"needle","call_id":"` + string(testCallB) + `"}`),
			wantReadErr: true,
		},
		{
			name:        "truncated after match",
			raw:         []byte(`{"call_id":"` + id + `","state":"ready","summary":"needle","segments":[{"speaker":"remote","start_ms":0,"end_ms":1,"text":"ok"`),
			wantReadErr: true,
		},
		{
			name:        "trailing garbage",
			raw:         []byte(`{"call_id":"` + id + `","state":"ready","summary":"needle","segments":[],"models":{"stt":"w"}} trailing`),
			wantReadErr: true,
		},
		{
			name:        "trailing comma object",
			raw:         []byte(`{"call_id":"` + id + `","summary":"needle",}`),
			wantReadErr: true,
		},
		{
			name:        "trailing comma array",
			raw:         []byte(`{"call_id":"` + id + `","segments":[{"text":"needle"},]}`),
			wantReadErr: true,
		},
		{
			name:        "invalid escape",
			raw:         []byte(`{"call_id":"` + id + `","state":"ready","summary":"bad \x needle","segments":[],"models":{"stt":"w"}}`),
			wantReadErr: true,
		},
		{
			name:        "truncated unicode escape",
			raw:         []byte(`{"call_id":"` + id + `","state":"ready","summary":"\u00e needle","segments":[],"models":{"stt":"w"}}`),
			wantReadErr: true,
		},
		{
			name:        "unescaped control byte",
			raw:         []byte("{\"call_id\":\"" + id + "\",\"state\":\"ready\",\"summary\":\"needle\nline2\",\"segments\":[],\"models\":{\"stt\":\"w\"}}"),
			wantReadErr: true,
		},
		{
			name:        "invalid number leading zero",
			raw:         []byte(`{"call_id":"` + id + `","state":"ready","segments":[{"speaker":"remote","start_ms":01,"end_ms":2,"text":"needle"}],"models":{"stt":"w"}}`),
			wantReadErr: true,
		},
		{
			name:        "invalid number dot",
			raw:         []byte(`{"call_id":"` + id + `","extra":1.}`),
			wantReadErr: true,
		},
		{
			name:        "invalid number exp",
			raw:         []byte(`{"call_id":"` + id + `","extra":1e+}`),
			wantReadErr: true,
		},
		{
			name:        "wrong summary type",
			raw:         []byte(`{"call_id":"` + id + `","summary":123}`),
			wantReadErr: true,
		},
		{
			name:        "wrong segments type",
			raw:         []byte(`{"call_id":"` + id + `","segments":"nope"}`),
			wantReadErr: true,
		},
		{
			name:        "wrong segment element type",
			raw:         []byte(`{"call_id":"` + id + `","segments":[123]}`),
			wantReadErr: true,
		},
		{
			name:        "wrong segment text type",
			raw:         []byte(`{"call_id":"` + id + `","segments":[{"text":123}]}`),
			wantReadErr: true,
		},
		{
			name:        "wrong call_id type",
			raw:         []byte(`{"call_id":123,"summary":"needle"}`),
			wantReadErr: true,
		},
		{
			name:        "exceeds encoding/json nesting depth",
			raw:         []byte(`{"call_id":"` + id + `","summary":"needle","x":` + strings.Repeat("[", 10005) + strings.Repeat("]", 10005) + `}`),
			wantReadErr: true,
		},
	}

	var buf TranscriptSearchBuf
	defer buf.Clear()

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			if err := os.WriteFile(rawPath, tc.raw, 0o600); err != nil {
				t.Fatal(err)
			}
			wantFields, readErr := readFieldsViaRead(diskFiles, testCallA)
			if (readErr != nil) != tc.wantReadErr {
				t.Fatalf("TranscriptFiles.Read error=%v, wantErr=%v", readErr, tc.wantReadErr)
			}

			gotFields, scanErr := collectScannedFields(testCallA, tc.raw, &buf)
			if (scanErr != nil) != (readErr != nil) {
				t.Fatalf("ScanTranscriptJSON error=%v, Read error=%v", scanErr, readErr)
			}
			if readErr == nil && !slices.Equal(gotFields, wantFields) {
				t.Fatalf("fields mismatch:\ngot:  %q\nwant: %q", gotFields, wantFields)
			}

			// Also test early-match return with both reusable buf and nil buf.
			for _, b := range []*TranscriptSearchBuf{&buf, nil} {
				matched, err := ScanTranscriptJSON(testCallA, tc.raw, b, nil, func(text []byte) bool {
					return strings.Contains(string(text), "needle")
				})
				if (err != nil) != (readErr != nil) {
					t.Fatalf("early-match error=%v, Read error=%v", err, readErr)
				}
				if readErr != nil {
					if matched {
						t.Fatalf("matched=true on file Read rejected (%v)", readErr)
					}
				} else if matched != tc.wantNeedle {
					t.Fatalf("matched=%v, want %v (fields=%q)", matched, tc.wantNeedle, wantFields)
				}
			}
		})
	}
}

func TestTranscriptSearchBufClearsOnGrowthAndError(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "state")
	fs, _, err := Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	diskFiles, err := fs.Transcripts()
	if err != nil {
		t.Fatal(err)
	}

	smallRec := &TranscriptRecord{
		TranscriptResponse: contract.TranscriptResponse{
			CallID:   testCallA,
			State:    contract.TranscriptReady,
			Language: "nl",
			Summary:  "klein \"geheim\" voor buffergroei",
			Segments: []contract.TranscriptSegment{},
		},
		Models: contract.WorkerModels{STT: "whisper-large-v3"},
	}
	largeSegs := make([]contract.TranscriptSegment, 450)
	for i := range largeSegs {
		largeSegs[i] = contract.TranscriptSegment{
			Speaker: contract.SpeakerRemote,
			StartMS: int64(i * 1000),
			EndMS:   int64(i*1000 + 800),
			Text:    fmt.Sprintf("Segment %03d %s", i, strings.Repeat("transcripttekst ", 15)),
		}
	}
	largeRec := &TranscriptRecord{
		TranscriptResponse: contract.TranscriptResponse{
			CallID:   testCallB,
			State:    contract.TranscriptReady,
			Language: "nl",
			Summary:  strings.Repeat("lang \"geheim\" ", 120),
			Segments: largeSegs,
		},
		Models: contract.WorkerModels{STT: "whisper-large-v3"},
	}
	if err := diskFiles.Write(smallRec); err != nil {
		t.Fatal(err)
	}
	if err := diskFiles.Write(largeRec); err != nil {
		t.Fatal(err)
	}

	var buf TranscriptSearchBuf
	smallRaw, err := diskFiles.ReadRaw(testCallA, &buf)
	if err != nil {
		t.Fatal(err)
	}
	oldRaw := buf.raw[:cap(buf.raw)]
	if _, err := collectScannedFields(testCallA, smallRaw, &buf); err != nil {
		t.Fatal(err)
	}
	oldUnesc := buf.unesc[:cap(buf.unesc)]
	if len(oldUnesc) == 0 {
		t.Fatal("expected escaped summary to populate buf.unesc")
	}

	// Reading and scanning the large transcript grows both buf.raw and buf.unesc.
	largeRaw, err := diskFiles.ReadRaw(testCallB, &buf)
	if err != nil {
		t.Fatal(err)
	}
	if len(largeRaw) <= len(oldRaw) {
		t.Fatalf("expected largeRaw (%d) > oldRaw cap (%d) to force growth", len(largeRaw), len(oldRaw))
	}
	assertZeroed(t, "replaced buf.raw", oldRaw)

	if _, err := collectScannedFields(testCallB, largeRaw, &buf); err != nil {
		t.Fatal(err)
	}
	if cap(buf.unesc) <= len(oldUnesc) {
		t.Fatalf("expected buf.unesc cap (%d) > oldUnesc cap (%d) to force growth", cap(buf.unesc), len(oldUnesc))
	}
	assertZeroed(t, "replaced buf.unesc", oldUnesc)

	// Invalid escape mid-string clears buf.unesc immediately before returning error.
	badEsc := []byte(`{"call_id":"` + string(testCallA) + `","state":"ready","summary":"geheim \"tekst\" \x","segments":[],"models":{"stt":"w"}}`)
	if _, err := collectScannedFields(testCallA, badEsc, &buf); err == nil {
		t.Fatal("expected error for invalid escape")
	}
	assertZeroed(t, "buf.unesc after error", buf.unesc[:cap(buf.unesc)])

	// A read error (opening a directory where a transcript file is expected)
	// clears buf.raw immediately before returning the error.
	dirCallID := contract.CallID("8b4e2d10-5c3f-4a29-9d4e-02b1f6c73e99")
	if err := os.Mkdir(filepath.Join(dir, "transcripts", string(dirCallID)+".json"), 0o700); err != nil {
		t.Fatal(err)
	}
	if _, err := diskFiles.ReadRaw(dirCallID, &buf); err == nil {
		t.Fatal("expected ReadRaw error on directory")
	}
	assertZeroed(t, "buf.raw after read error", buf.raw[:cap(buf.raw)])

	// Final Clear zeroes active backing arrays before releasing references.
	finalRaw := buf.raw[:cap(buf.raw)]
	finalUnesc := buf.unesc[:cap(buf.unesc)]
	buf.Clear()
	assertZeroed(t, "cleared buf.raw", finalRaw)
	assertZeroed(t, "cleared buf.unesc", finalUnesc)
}

func TestTranscriptReadRawConcurrentWriteAndDelete(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "state")
	fs, _, err := Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	diskFiles, err := fs.Transcripts()
	if err != nil {
		t.Fatal(err)
	}

	makeRec := func(id contract.CallID, text string) *TranscriptRecord {
		return &TranscriptRecord{
			TranscriptResponse: contract.TranscriptResponse{
				CallID:   id,
				State:    contract.TranscriptReady,
				Language: "nl",
				Summary:  text,
				Segments: []contract.TranscriptSegment{
					{Speaker: contract.SpeakerRemote, StartMS: 0, EndMS: 500, Text: text},
				},
			},
			Models: contract.WorkerModels{STT: "whisper-large-v3"},
		}
	}

	for name, tf := range map[string]*TranscriptFiles{"disk": diskFiles, "mem": MemoryTranscripts()} {
		t.Run(name, func(t *testing.T) {
			if err := tf.Write(makeRec(testCallA, "version-one")); err != nil {
				t.Fatal(err)
			}
			var wg sync.WaitGroup
			stop := make(chan struct{})

			// Writer alternating between version-one, version-two, and delete.
			wg.Add(1)
			go func() {
				defer wg.Done()
				for i := 0; i < 60; i++ {
					switch i % 3 {
					case 0:
						_ = tf.Write(makeRec(testCallA, "version-one"))
					case 1:
						_ = tf.Write(makeRec(testCallA, "version-two"))
					case 2:
						_ = tf.Delete(testCallA)
					}
				}
				close(stop)
			}()

			// Readers scanning concurrently.
			errCh := make(chan error, 4)
			for r := 0; r < 4; r++ {
				wg.Add(1)
				go func() {
					defer wg.Done()
					var buf TranscriptSearchBuf
					defer buf.Clear()
					for {
						select {
						case <-stop:
							return
						default:
						}
						raw, err := tf.ReadRaw(testCallA, &buf)
						if errors.Is(err, ErrNoTranscript) {
							continue
						}
						if err != nil {
							errCh <- fmt.Errorf("ReadRaw: %w", err)
							return
						}
						fields, err := collectScannedFields(testCallA, raw, &buf)
						if err != nil {
							errCh <- fmt.Errorf("ScanTranscriptJSON: %w", err)
							return
						}
						if !slices.Equal(fields, []string{"version-one", "version-one"}) &&
							!slices.Equal(fields, []string{"version-two", "version-two"}) {
							errCh <- fmt.Errorf("unexpected fields: %q", fields)
							return
						}
					}
				}()
			}

			wg.Wait()
			close(errCh)
			for err := range errCh {
				t.Fatal(err)
			}
		})
	}
}
