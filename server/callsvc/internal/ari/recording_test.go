package ari

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"sync"
	"testing"
)

func TestHTTPClientRecordingCalls(t *testing.T) {
	var mu sync.Mutex
	var calls []string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if u, p, ok := r.BasicAuth(); !ok || u != "u" || p != "p" {
			http.Error(w, "unauthorized", http.StatusUnauthorized)
			return
		}
		mu.Lock()
		calls = append(calls, r.Method+" "+r.URL.Path+"?"+r.URL.RawQuery)
		mu.Unlock()
		switch {
		case r.Method == http.MethodPost && r.URL.Path == "/ari/channels/trunk-1/snoop":
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write([]byte(`{"id":"snoop-1","name":"Snoop/trunk-1-00000001"}`))
		case r.Method == http.MethodPost && r.URL.Path == "/ari/channels/snoop-1/record":
			w.WriteHeader(http.StatusCreated)
			_, _ = w.Write([]byte(`{"name":"rec","state":"queued"}`))
		case r.Method == http.MethodGet && r.URL.Path == "/ari/recordings/live/link-a-remote":
			_, _ = w.Write([]byte(`{"name":"link-a-remote","format":"wav16","target_uri":"channel:snoop-1","state":"recording","duration":0}`))
		case r.Method == http.MethodGet && r.URL.Path == "/ari/recordings/live/over":
			http.Error(w, `{"message":"Recording not found"}`, http.StatusNotFound)
		case r.Method == http.MethodGet && r.URL.Path == "/ari/recordings/stored":
			_, _ = w.Write([]byte(`[{"name":"link-a-remote","format":"wav16"},{"name":"other","format":"wav"}]`))
		case r.Method == http.MethodDelete && r.URL.Path == "/ari/recordings/stored/gone":
			http.Error(w, `{"message":"Recording not found"}`, http.StatusNotFound)
		case r.Method == http.MethodDelete && r.URL.Path == "/ari/recordings/stored/broken":
			http.Error(w, `{"message":"secret detail"}`, http.StatusInternalServerError)
		case r.Method == http.MethodDelete:
			w.WriteHeader(http.StatusNoContent)
		default:
			http.Error(w, "unexpected", http.StatusBadRequest)
		}
	}))
	defer srv.Close()

	c, err := NewHTTPClient(Config{BaseURL: srv.URL, Username: "u", Password: "p", App: "link"})
	if err != nil {
		t.Fatal(err)
	}
	ctx := context.Background()
	var rec Recorder = c

	ch, err := rec.SnoopChannel(ctx, "trunk-1", SnoopParams{Spy: "in", App: "link", AppArgs: "snoop,call,remote", SnoopID: "snoop-1"})
	if err != nil || ch.ID != "snoop-1" {
		t.Fatalf("SnoopChannel = %+v, %v", ch, err)
	}
	if err := rec.RecordChannel(ctx, "snoop-1", RecordParams{Name: "link-a-remote", Format: "wav16", MaxDurationSeconds: 7200}); err != nil {
		t.Fatalf("RecordChannel: %v", err)
	}
	if err := rec.RecordChannel(ctx, "snoop-1", RecordParams{Format: "wav16"}); err == nil {
		t.Fatal("RecordChannel without a name succeeded")
	}
	var live LiveRecorder = c
	lr, err := live.LiveRecording(ctx, "link-a-remote")
	if err != nil || lr.Name != "link-a-remote" || lr.State != RecordingRecording || lr.TargetURI != ChannelTarget("snoop-1") {
		t.Fatalf("LiveRecording = %+v, %v", lr, err)
	}
	if _, err := live.LiveRecording(ctx, "over"); !errors.Is(err, ErrNotFound) {
		t.Fatalf("LiveRecording of a finished recording: %v", err)
	}
	if _, err := live.LiveRecording(ctx, ""); err == nil {
		t.Fatal("LiveRecording without a name succeeded")
	}
	list, err := rec.ListStoredRecordings(ctx)
	if err != nil || len(list) != 2 || list[0].Name != "link-a-remote" || list[0].Format != "wav16" {
		t.Fatalf("ListStoredRecordings = %+v, %v", list, err)
	}
	if err := rec.DeleteStoredRecording(ctx, "link-a-remote"); err != nil {
		t.Fatalf("DeleteStoredRecording: %v", err)
	}
	if err := rec.DeleteStoredRecording(ctx, "gone"); err != nil {
		t.Fatalf("DeleteStoredRecording of a missing recording: %v", err)
	}
	err = rec.DeleteStoredRecording(ctx, "broken")
	if err == nil {
		t.Fatal("DeleteStoredRecording of a failing recording succeeded")
	}
	if got := err.Error(); got != "ari DELETE /ari/recordings/stored/broken: status 500" {
		t.Fatalf("error carries the body: %q", got)
	}

	want := []string{
		"POST /ari/channels/trunk-1/snoop?app=link&appArgs=snoop%2Ccall%2Cremote&snoopId=snoop-1&spy=in&whisper=none",
		"POST /ari/channels/snoop-1/record?beep=false&format=wav16&ifExists=fail&maxDurationSeconds=7200&name=link-a-remote&terminateOn=none",
		"GET /ari/recordings/live/link-a-remote?",
		"GET /ari/recordings/live/over?",
		"GET /ari/recordings/stored?",
		"DELETE /ari/recordings/stored/link-a-remote?",
		"DELETE /ari/recordings/stored/gone?",
		"DELETE /ari/recordings/stored/broken?",
	}
	mu.Lock()
	defer mu.Unlock()
	if len(calls) != len(want) {
		t.Fatalf("calls = %q", calls)
	}
	for i := range want {
		if calls[i] != want[i] {
			t.Errorf("call %d = %q, want %q", i, calls[i], want[i])
		}
	}
}

// TestRecordingEventShape: the Recording* events as Asterisk sends them
// (res_stasis_recording.c: the type, a timestamp and the live recording)
// decode with the recording's exact name, target and state.
func TestRecordingEventShape(t *testing.T) {
	for _, tc := range []struct {
		raw, typ, state string
	}{
		{`{"type":"RecordingStarted","timestamp":"2026-12-16T10:00:00.000+0100","application":"link",` +
			`"recording":{"name":"link-c-remote","format":"wav16","target_uri":"channel:link-snoop-c-remote","state":"recording"}}`,
			EventRecordingStarted, RecordingRecording},
		{`{"type":"RecordingFinished","timestamp":"2026-12-16T10:00:01.000+0100","application":"link",` +
			`"recording":{"name":"link-c-remote","format":"wav16","target_uri":"channel:link-snoop-c-remote","state":"done","duration":1,"talking_duration":0,"silence_duration":1}}`,
			EventRecordingFinished, RecordingDone},
		{`{"type":"RecordingFailed","timestamp":"2026-12-16T10:00:01.000+0100","application":"link",` +
			`"recording":{"name":"link-c-remote","format":"wav16","target_uri":"channel:link-snoop-c-remote","state":"failed","cause":"Cannot record channel while in bridge"}}`,
			EventRecordingFailed, RecordingFailed},
	} {
		var ev Event
		if err := json.Unmarshal([]byte(tc.raw), &ev); err != nil {
			t.Fatal(err)
		}
		if ev.Type != tc.typ || ev.Channel != nil || ev.Recording == nil {
			t.Fatalf("%s: decoded %+v", tc.typ, ev)
		}
		r := ev.Recording
		if r.Name != "link-c-remote" || r.Format != "wav16" || r.TargetURI != ChannelTarget("link-snoop-c-remote") || r.State != tc.state {
			t.Errorf("%s: recording %+v", tc.typ, r)
		}
	}
}
