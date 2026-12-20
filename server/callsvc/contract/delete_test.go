package contract

import (
	"bytes"
	"encoding/json"
	"strings"
	"testing"
)

const (
	delA = "3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70"
	delB = "5a6b7c8d-9e0f-4a1b-8c2d-3e4f5a6b7c8d"
)

func manyIDs(n int) []string {
	out := make([]string, n)
	for i := range out {
		out[i] = newUUIDv4()
	}
	return out
}

func TestHistoryDeleteRequestValidate(t *testing.T) {
	ids, fe := HistoryDeleteRequest{CallIDs: []CallID{delA, delB, delA}}.Validate()
	if fe != nil || len(ids) != 2 || ids[0] != delA || ids[1] != delB {
		t.Fatalf("got %v, %v; want [a b] without the duplicate", ids, fe)
	}
	toCallIDs := func(s []string) []CallID {
		out := make([]CallID, len(s))
		for i, v := range s {
			out[i] = CallID(v)
		}
		return out
	}
	if _, fe := (HistoryDeleteRequest{CallIDs: toCallIDs(manyIDs(MaxHistoryDeleteIDs))}).Validate(); fe != nil {
		t.Fatalf("200 ids refused: %v", fe)
	}
	bad := map[string][]CallID{
		"missing":   nil,
		"empty":     {},
		"too many":  toCallIDs(manyIDs(MaxHistoryDeleteIDs + 1)),
		"uppercase": {CallID(strings.ToUpper(delA))},
		"not uuid":  {"call-1"},
		"one bad":   {delA, ""},
	}
	for name, in := range bad {
		if _, fe := (HistoryDeleteRequest{CallIDs: in}).Validate(); fe == nil || fe.Code != ErrInvalidField || fe.Field != HistoryDeleteField {
			t.Errorf("%s: got %v, want invalid_field call_ids", name, fe)
		}
	}
}

func decodeSMSDelete(t *testing.T, body string) SMSDeleteRequest {
	t.Helper()
	var r SMSDeleteRequest
	dec := json.NewDecoder(bytes.NewReader([]byte(body)))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&r); err != nil {
		t.Fatalf("decode %s: %v", body, err)
	}
	return r
}

func TestSMSDeleteRequestValidate(t *testing.T) {
	ids, peer, fe := decodeSMSDelete(t, `{"message_ids":["`+delA+`","`+delA+`","`+delB+`"]}`).Validate()
	if fe != nil || peer != "" || len(ids) != 2 || ids[0] != delA || ids[1] != delB {
		t.Fatalf("ids: got %v %q %v", ids, peer, fe)
	}
	ids, peer, fe = decodeSMSDelete(t, `{"peer":" +31612345678 "}`).Validate()
	if fe != nil || ids != nil || peer != "+31612345678" {
		t.Fatalf("peer: got %v %q %v", ids, peer, fe)
	}
	if _, peer, fe := decodeSMSDelete(t, `{"peer":"Odido"}`).Validate(); fe != nil || peer != "Odido" {
		t.Fatalf("an alphanumeric sender is a peer too: %q %v", peer, fe)
	}
	cases := []struct {
		about, body, field string
	}{
		{"neither", `{}`, SMSDeleteIDsField},
		{"null ids", `{"message_ids":null}`, SMSDeleteIDsField},
		{"both", `{"message_ids":["` + delA + `"],"peer":"+31612345678"}`, SMSDeleteIDsField},
		{"both, ids empty", `{"message_ids":[],"peer":"+31612345678"}`, SMSDeleteIDsField},
		{"empty ids", `{"message_ids":[]}`, SMSDeleteIDsField},
		{"bad id", `{"message_ids":["nope"]}`, SMSDeleteIDsField},
		{"blank peer", `{"peer":"  "}`, SMSDeletePeerField},
		{"empty peer", `{"peer":""}`, SMSDeletePeerField},
		{"long peer", `{"peer":"` + strings.Repeat("1", 65) + `"}`, SMSDeletePeerField},
	}
	for _, c := range cases {
		if _, _, fe := decodeSMSDelete(t, c.body).Validate(); fe == nil || fe.Code != ErrInvalidField || fe.Field != c.field {
			t.Errorf("%s: got %v, want invalid_field %s", c.about, fe, c.field)
		}
	}
	many := make([]MessageID, MaxSMSDeleteIDs+1)
	for i, s := range manyIDs(len(many)) {
		many[i] = MessageID(s)
	}
	if _, _, fe := (SMSDeleteRequest{MessageIDs: many[:MaxSMSDeleteIDs]}).Validate(); fe != nil {
		t.Fatalf("500 ids refused: %v", fe)
	}
	if _, _, fe := (SMSDeleteRequest{MessageIDs: many}).Validate(); fe == nil || fe.Field != SMSDeleteIDsField {
		t.Fatalf("501 ids: got %v", fe)
	}
}

// TestDeleteBodiesFitTheCap: the largest valid requests, pretty-printed,
// stay under MaxDeleteRequestBodyBytes.
func TestDeleteBodiesFitTheCap(t *testing.T) {
	for _, n := range []int{MaxHistoryDeleteIDs, MaxSMSDeleteIDs} {
		b, err := json.MarshalIndent(map[string][]string{"message_ids": manyIDs(n)}, "", "    ")
		if err != nil {
			t.Fatal(err)
		}
		if len(b) > MaxDeleteRequestBodyBytes {
			t.Errorf("%d ids take %d bytes, over the %d cap", n, len(b), MaxDeleteRequestBodyBytes)
		}
	}
}
