package httpapi

import (
	"bytes"
	"encoding/json"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

// TestHistorySearchRoute: POST /v1/history/search is an authenticated
// device route that answers a HistoryResponse, refuses bad bodies like the
// other JSON routes and never logs the query.
func TestHistorySearchRoute(t *testing.T) {
	env := newHistoryEnv(t, nil)
	ios := env.enroll("iPhone Duo", contract.PlatformIOS, true)
	tok := ios.Credentials.APIToken
	fixture, err := os.ReadFile(filepath.Join("..", "..", "api", "fixtures", "history_search_request.json"))
	if err != nil {
		t.Fatal(err)
	}
	post := func(token, remote, body string) *httpResult {
		rec := doReq(env.devH, http.MethodPost, contract.PathHistorySearch, remote, token, body)
		return &httpResult{code: rec.Code, body: rec.Body.Bytes()}
	}

	res := post(tok, lanAddr, string(fixture))
	if res.code != http.StatusOK {
		t.Fatalf("fixture: %d %s", res.code, res.body)
	}
	dec := json.NewDecoder(bytes.NewReader(res.body))
	dec.DisallowUnknownFields()
	var hr contract.HistoryResponse
	if err := dec.Decode(&hr); err != nil || hr.Entries == nil || hr.NextBefore != "" {
		t.Fatalf("empty search: %v %s", err, res.body)
	}

	for _, tc := range []struct {
		token, remote, body string
		status              int
		code                contract.ErrorCode
		field               string
	}{
		{"", lanAddr, `{"query":"afspraak"}`, 401, contract.ErrUnauthorized, ""},
		{tok, "203.0.113.5:1", `{"query":"afspraak"}`, 403, contract.ErrForbidden, ""},
		{tok, lanAddr, `{"query":"afspraak","limit":5}`, 400, contract.ErrBadRequest, ""},
		{tok, lanAddr, `{"query":7}`, 400, contract.ErrBadRequest, ""},
		{tok, lanAddr, `null`, 400, contract.ErrBadRequest, ""},
		{tok, lanAddr, `{}`, 422, contract.ErrInvalidField, "query"},
		{tok, lanAddr, `{"query":"   "}`, 422, contract.ErrInvalidField, "query"},
		{tok, lanAddr, `{"query":"` + strings.Repeat("a", 121) + `"}`, 422, contract.ErrInvalidField, "query"},
		{tok, lanAddr, `{"query":"afspraak","before":""}`, 422, contract.ErrInvalidField, "before"},
		{tok, lanAddr, `{"query":"afspraak","before":"edited"}`, 422, contract.ErrInvalidField, "before"},
	} {
		res := post(tc.token, tc.remote, tc.body)
		if res.code != tc.status {
			t.Errorf("%s: %d %s", tc.body, res.code, res.body)
			continue
		}
		if e := errorOf(t, res); e.Code != tc.code || e.Field != tc.field {
			t.Errorf("%s: %+v", tc.body, e)
		}
	}
	if res := post(tok, lanAddr, `{"query":"afspraak","before":null}`); res.code != http.StatusOK {
		t.Fatalf("before null: %d %s", res.code, res.body)
	}
	if rec := doReq(env.devH, http.MethodGet, contract.PathHistorySearch, lanAddr, tok, nil); rec.Code != http.StatusMethodNotAllowed {
		t.Fatalf("GET: %d", rec.Code)
	}
	if strings.Contains(env.logs.String(), "afspraak") {
		t.Fatal("the query reached the log")
	}
}
