package contract

import (
	"bytes"
	"encoding/json"
	"os"
	"reflect"
	"strings"
	"testing"
)

// transcriptsVectorsFile holds the MergeTranscripts and TranscriptsNotice
// vectors. The Kotlin and Swift ports read its patch_cases.
const transcriptsVectorsFile = "testdata/transcripts_rules.json"

type transcriptsPatchCase struct {
	About  string                 `json:"about"`
	Stored Transcripts            `json:"stored"`
	Patch  *TranscriptsPatch      `json:"patch"`
	Want   *Transcripts           `json:"want"`
	Error  *favouritesVectorError `json:"error"`
	Notice *ServerChange          `json:"notice"`
}

func TestTranscriptsPatchRules(t *testing.T) {
	b, err := os.ReadFile(transcriptsVectorsFile)
	if err != nil {
		t.Fatal(err)
	}
	dec := json.NewDecoder(bytes.NewReader(b))
	dec.DisallowUnknownFields()
	var file struct {
		Description string                 `json:"description"`
		PatchCases  []transcriptsPatchCase `json:"patch_cases"`
	}
	if err := dec.Decode(&file); err != nil || file.Description == "" {
		t.Fatalf("%s: %v", transcriptsVectorsFile, err)
	}
	notices := map[ServerChange]bool{}
	seen := map[string]bool{}
	errors := 0
	for _, v := range file.PatchCases {
		if v.About == "" || seen[v.About] {
			t.Errorf("vector %q: about missing or repeated", v.About)
		}
		seen[v.About] = true
		if (v.Want == nil) == (v.Error == nil) {
			t.Errorf("%s: needs exactly one of \"want\" and \"error\"", v.About)
			continue
		}
		got, fe := MergeTranscripts(v.Stored, v.Patch)
		if v.Error != nil {
			errors++
			if v.Error.Status != 422 || v.Error.Code != ErrInvalidField || v.Error.Field != TranscriptsField {
				t.Errorf("%s: error %+v is not a 422 invalid_field on transcripts", v.About, *v.Error)
			}
			if fe == nil || fe.Code != v.Error.Code || fe.Field != v.Error.Field {
				t.Errorf("%s: MergeTranscripts = %+v, %v; want %s on %s", v.About, got, fe, v.Error.Code, v.Error.Field)
			}
			if v.Notice != nil {
				t.Errorf("%s: a refused patch has a notice", v.About)
			}
			if v.Patch != nil {
				version := int64(1)
				if _, fe := MergeSettings(Settings{QuietHours: DefaultQuietHours(), BatteryCare: DefaultBatteryCare(), Transcripts: v.Stored},
					PatchSettingsRequest{Version: &version, Transcripts: v.Patch}); fe == nil || fe.Field != v.Error.Field {
					t.Errorf("%s: MergeSettings gave %v", v.About, fe)
				}
			}
			continue
		}
		if fe != nil || got != *v.Want || !got.Valid() {
			t.Errorf("%s: MergeTranscripts = %+v, %v; want %+v", v.About, got, fe, *v.Want)
			continue
		}
		want := ServerChange("")
		if v.Notice != nil {
			want = *v.Notice
			notices[want] = true
		}
		if n := TranscriptsNotice(v.Stored, got); n != want {
			t.Errorf("%s: TranscriptsNotice = %q, want %q", v.About, n, want)
		}
	}
	if len(file.PatchCases) < 6 || errors < 2 {
		t.Errorf("%d patch vectors, %d errors: the file lost coverage", len(file.PatchCases), errors)
	}
	for _, c := range []ServerChange{ServerChangeTranscriptsOn, ServerChangeTranscriptsOff} {
		if !notices[c] {
			t.Errorf("no vector gives notice %s", c)
		}
	}
}

// TestTranscriptFixtures: the history fixture marks a ready transcript,
// the ready fixture is what ReadyTranscript makes of a valid worker
// result, the pending one what NewTranscriptResponse gives, and the event
// names the ready call.
func TestTranscriptFixtures(t *testing.T) {
	var ready TranscriptResponse
	if err := json.Unmarshal(readFixture(t, "transcript_response_ready.json"), &ready); err != nil {
		t.Fatal(err)
	}
	var history HistoryResponse
	if err := json.Unmarshal(readFixture(t, "history_response.json"), &history); err != nil {
		t.Fatal(err)
	}
	found := false
	for _, h := range history.Entries {
		if h.CallID == ready.CallID {
			found = h.Transcript == TranscriptReady
		}
	}
	if !found {
		t.Errorf("history_response.json has no ready transcript for %s", ready.CallID)
	}
	// The worker result behind it.
	result := WorkerResultRequest{Language: ready.Language, Summary: ready.Summary, Segments: []WorkerSegment{},
		Models: WorkerModels{STT: "whisper-large-v3", LLM: "gemma-4-31B_q4_0-it"}}
	for _, s := range ready.Segments {
		track := WorkerTrackRemote
		if s.Speaker == SpeakerOwner {
			track = WorkerTrackOwner
		}
		result.Segments = append(result.Segments, WorkerSegment{Track: track, StartMS: s.StartMS, EndMS: s.EndMS, Text: s.Text})
	}
	if fe := result.Validate(); fe != nil {
		t.Fatalf("the ready fixture is no worker result: %v", fe)
	}
	if got := ReadyTranscript(ready.CallID, result); !reflect.DeepEqual(got, ready) {
		t.Errorf("ReadyTranscript = %+v, fixture %+v", got, ready)
	}
	// Every worker fixture's result makes a valid transcript.
	for _, name := range []string{"result_request.json", "result_request_silent.json"} {
		var r WorkerResultRequest
		b, err := os.ReadFile("testdata/worker/" + name)
		if err != nil || json.Unmarshal(b, &r) != nil {
			t.Fatalf("%s: %v", name, err)
		}
		tr := ReadyTranscript(ready.CallID, r)
		if fe := tr.Validate(); fe != nil {
			t.Errorf("%s: transcript invalid: %v", name, fe)
		}
		if out, _ := json.Marshal(tr); name == "result_request_silent.json" &&
			string(out) != `{"call_id":"5a6b7c8d-9e0f-4a1b-8c2d-3e4f5a6b7c8d","state":"ready","language":"nl","segments":[]}` {
			t.Errorf("silent transcript encodes as %s", out)
		}
	}

	var pending TranscriptResponse
	if err := json.Unmarshal(readFixture(t, "transcript_response_pending.json"), &pending); err != nil {
		t.Fatal(err)
	}
	if got := NewTranscriptResponse(pending.CallID, TranscriptPending); !reflect.DeepEqual(got, pending) {
		t.Errorf("pending fixture %+v, NewTranscriptResponse %+v", pending, got)
	}
	if b, _ := json.Marshal(NewTranscriptResponse(pending.CallID, TranscriptFailed)); string(b) !=
		`{"call_id":"7f3a1c90-4b2e-4f18-8c3d-91a0e5b62d11","state":"failed","segments":[]}` {
		t.Errorf("failed transcript encodes as %s", b)
	}

	var ev TranscriptEvent
	if err := json.Unmarshal(readFixture(t, "transcript_event.json"), &ev); err != nil {
		t.Fatal(err)
	}
	if ev != (TranscriptEvent{CallID: ready.CallID, State: TranscriptReady}) {
		t.Errorf("event %+v", ev)
	}
	var nf ErrorResponse
	if err := json.Unmarshal(readFixture(t, "error_transcript_not_found.json"), &nf); err != nil || nf.Error.Code != ErrNotFound {
		t.Errorf("not found fixture %+v (%v)", nf, err)
	}
	if !containsValue(DevicePaths, PathCallTranscript) || !containsValue(AllEventTypes, EventTranscript) ||
		CallPath(PathCallTranscript, ready.CallID) != "/v1/calls/5a6b7c8d-9e0f-4a1b-8c2d-3e4f5a6b7c8d/transcript" {
		t.Error("the transcript path or event is not listed")
	}
}

func TestTranscriptValidate(t *testing.T) {
	valid := func() TranscriptResponse {
		return TranscriptResponse{CallID: "5a6b7c8d-9e0f-4a1b-8c2d-3e4f5a6b7c8d", State: TranscriptReady, Language: "nl",
			Summary: "Kort gesprek.\n\nTerugbellen: morgen.",
			Segments: []TranscriptSegment{
				{Speaker: SpeakerRemote, StartMS: 0, EndMS: 900, Text: "Hallo"},
				{Speaker: SpeakerAssistant, StartMS: 900, EndMS: 2000, Text: "Goedemiddag, u spreekt met de assistent van Alex."},
				{Speaker: SpeakerOwner, StartMS: 900, EndMS: MaxTranscriptOffsetMS, Text: "Ik neem het over."},
			}}
	}
	if fe := valid().Validate(); fe != nil {
		t.Fatalf("valid transcript refused: %v", fe)
	}
	noSummary := valid()
	noSummary.Summary = ""
	if fe := noSummary.Validate(); fe != nil {
		t.Errorf("a ready transcript without summary refused: %v", fe)
	}
	for _, st := range []TranscriptState{TranscriptPending, TranscriptFailed} {
		if fe := NewTranscriptResponse("5a6b7c8d-9e0f-4a1b-8c2d-3e4f5a6b7c8d", st).Validate(); fe != nil {
			t.Errorf("%s refused: %v", st, fe)
		}
	}
	long := strings.Repeat("a", MaxTranscriptSegmentTextRunes)
	for _, c := range []struct {
		name  string
		edit  func(*TranscriptResponse)
		field string
	}{
		{"bad call id", func(r *TranscriptResponse) { r.CallID = "X" }, "call_id"},
		{"bad state", func(r *TranscriptResponse) { r.State = "done" }, "state"},
		{"null segments", func(r *TranscriptResponse) { r.Segments = nil }, "segments"},
		{"pending with language", func(r *TranscriptResponse) {
			r.State, r.Summary, r.Segments = TranscriptPending, "", []TranscriptSegment{}
		}, "language"},
		{"failed with summary", func(r *TranscriptResponse) {
			r.State, r.Language, r.Segments = TranscriptFailed, "", []TranscriptSegment{}
		}, "summary"},
		{"pending with segments", func(r *TranscriptResponse) { r.State, r.Language, r.Summary = TranscriptPending, "", "" }, "segments"},
		{"no language", func(r *TranscriptResponse) { r.Language = "" }, "language"},
		{"auto language", func(r *TranscriptResponse) { r.Language = "auto" }, "language"},
		{"bad speaker", func(r *TranscriptResponse) { r.Segments[0].Speaker = "both" }, "segments[0].speaker"},
		{"negative start", func(r *TranscriptResponse) { r.Segments[0].StartMS = -1 }, "segments[0].start_ms"},
		{"end before start", func(r *TranscriptResponse) { r.Segments[1].EndMS = 800 }, "segments[1].end_ms"},
		{"past two hours", func(r *TranscriptResponse) { r.Segments[2].EndMS = MaxTranscriptOffsetMS + 1 }, "segments[2].end_ms"},
		{"blank text", func(r *TranscriptResponse) { r.Segments[0].Text = " " }, "segments[0].text"},
		{"newline in text", func(r *TranscriptResponse) { r.Segments[0].Text = "a\nb" }, "segments[0].text"},
		{"long text", func(r *TranscriptResponse) { r.Segments[0].Text = long + "a" }, "segments[0].text"},
		{"out of order", func(r *TranscriptResponse) { r.Segments[1].StartMS = 1000 }, "segments[2].start_ms"},
		{"blank summary", func(r *TranscriptResponse) { r.Summary = "\n " }, "summary"},
		{"control in summary", func(r *TranscriptResponse) { r.Summary = "a\tb" }, "summary"},
		{"too many segments", func(r *TranscriptResponse) {
			r.Segments = make([]TranscriptSegment, MaxTranscriptSegments+1)
		}, "segments"},
		{"too much text", func(r *TranscriptResponse) {
			r.Segments = make([]TranscriptSegment, MaxTranscriptTextBytes/len(long)+1)
			for i := range r.Segments {
				r.Segments[i] = TranscriptSegment{Speaker: SpeakerRemote, Text: long}
			}
		}, "segments"},
	} {
		r := valid()
		r.Segments = append([]TranscriptSegment(nil), r.Segments...)
		c.edit(&r)
		if fe := r.Validate(); fe == nil || fe.Code != ErrInvalidField || fe.Field != c.field {
			t.Errorf("%s: %v, want invalid_field %s", c.name, fe, c.field)
		}
	}
	for _, e := range []TranscriptEvent{{CallID: "bad", State: TranscriptReady}, {CallID: "5a6b7c8d-9e0f-4a1b-8c2d-3e4f5a6b7c8d", State: ""}} {
		if e.Validate() == nil {
			t.Errorf("event %+v accepted", e)
		}
	}
	if SpeakerForTrack(WorkerTrackOwner) != SpeakerOwner || SpeakerForTrack(WorkerTrackRemote) != SpeakerRemote {
		t.Error("track to speaker")
	}
}

// TestHistoryTranscript: only a connected call has a transcript, and only
// a known state.
func TestHistoryTranscript(t *testing.T) {
	var history HistoryResponse
	if err := json.Unmarshal(readFixture(t, "history_response.json"), &history); err != nil {
		t.Fatal(err)
	}
	missed, done := history.Entries[0], history.Entries[1]
	if missed.AnsweredAt != nil || done.AnsweredAt == nil {
		t.Fatal("fixture changed")
	}
	if done.Transcript != TranscriptReady || done.Summary == "" {
		t.Fatal("fixture changed: the completed call has a ready transcript with a summary")
	}
	for _, st := range AllTranscriptStates {
		e := done
		e.Transcript = st
		if st != TranscriptReady {
			e.Summary = ""
		}
		if fe := e.Validate(); fe != nil {
			t.Errorf("%s refused: %v", st, fe)
		}
		e = missed
		e.Transcript = st
		if fe := e.Validate(); fe == nil || fe.Field != "transcript" {
			t.Errorf("%s on a call that never connected: %v", st, fe)
		}
	}
	// The summary goes only with a ready transcript, as one short line.
	for name, mutate := range map[string]func(*HistoryEntry){
		"pending":    func(e *HistoryEntry) { e.Transcript = TranscriptPending },
		"none":       func(e *HistoryEntry) { e.Transcript = "" },
		"too long":   func(e *HistoryEntry) { e.Summary = strings.Repeat("a", MaxHistorySummaryRunes+1) },
		"a new line": func(e *HistoryEntry) { e.Summary = "De garage belde.\nMeer niet." },
	} {
		e := done
		mutate(&e)
		if fe := e.Validate(); fe == nil || fe.Field != "summary" {
			t.Errorf("summary %s: %v", name, fe)
		}
	}
	e := done
	e.Summary = ""
	e.Transcript = "maybe"
	if fe := e.Validate(); fe == nil || fe.Field != "transcript" {
		t.Errorf("unknown state: %v", fe)
	}
	e.Transcript = ""
	if out, _ := json.Marshal(e); strings.Contains(string(out), "transcript") {
		t.Errorf("no transcript encodes as %s", out)
	}
}
