package ari

import (
	"context"
	"net/http"
	"net/http/httptest"
	"net/url"
	"testing"
)

func TestHTTPClientMediaCalls(t *testing.T) {
	var got []*http.Request
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		got = append(got, r)
		switch {
		case r.Method == http.MethodPost && r.URL.Path == "/ari/channels/externalMedia":
			_, _ = w.Write([]byte(`{"id":"link-assistant-x","name":"WebSocket/INCOMING/f(json)-00000001","channelvars":{"MEDIA_WEBSOCKET_CONNECTION_ID":"conn-1"}}`))
		case r.Method == http.MethodPost && r.URL.Path == "/ari/channels/trunk-1/play":
			w.WriteHeader(http.StatusCreated)
			_, _ = w.Write([]byte(`{"id":"pb"}`))
		default:
			http.Error(w, "unexpected", http.StatusBadRequest)
		}
	}))
	defer srv.Close()
	c, err := NewHTTPClient(Config{BaseURL: srv.URL, Username: "u", Password: "p", App: "link"})
	if err != nil {
		t.Fatal(err)
	}
	var m MediaChannels = c
	ch, err := m.CreateExternalMedia(context.Background(), ExternalMediaParams{App: "link", ChannelID: "link-assistant-x", Format: "slin16"})
	if err != nil || ch.ID != "link-assistant-x" || ch.ChannelVars[MediaConnectionVar] != "conn-1" {
		t.Fatalf("CreateExternalMedia = %+v, %v", ch, err)
	}
	q := got[0].URL.Query()
	want := url.Values{"app": {"link"}, "channelId": {"link-assistant-x"}, "external_host": {"INCOMING"}, "transport": {"websocket"},
		"encapsulation": {"none"}, "connection_type": {"server"}, "format": {"slin16"}, "direction": {"both"}, "transport_data": {"f(json)"}}
	if q.Encode() != want.Encode() {
		t.Fatalf("externalMedia query %s, want %s", q.Encode(), want.Encode())
	}
	if _, err := m.CreateExternalMedia(context.Background(), ExternalMediaParams{App: "link"}); err == nil {
		t.Fatal("no format accepted")
	}
	if err := m.PlayMedia(context.Background(), "trunk-1", "tone:congestion;tonezone=nl"); err != nil {
		t.Fatal(err)
	}
	if q := got[1].URL.Query(); q.Get("media") != "tone:congestion;tonezone=nl" {
		t.Fatalf("play query %v", q)
	}
}
