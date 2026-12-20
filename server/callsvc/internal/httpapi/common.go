package httpapi

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"strconv"
	"strings"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/engine"
)

func writeJSON(w http.ResponseWriter, status int, v any) {
	b, err := json.Marshal(v)
	if err != nil {
		writeError(w, contract.ErrInternal, "failed to encode response", "", 0)
		return
	}
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(status)
	_, _ = w.Write(b)
	_, _ = w.Write([]byte("\n"))
}

func writeError(w http.ResponseWriter, code contract.ErrorCode, msg, field string, retryAfterS int) {
	if retryAfterS > 0 {
		w.Header().Set(contract.HeaderRetryAfter, strconv.Itoa(retryAfterS))
	}
	writeJSON(w, code.HTTPStatus(), contract.ErrorResponse{
		Error: contract.ErrorBody{
			Code:              code,
			Message:           msg,
			Field:             field,
			RetryAfterSeconds: retryAfterS,
		},
	})
}

func writeMethodNotAllowed(w http.ResponseWriter, allow string) {
	if allow != "" {
		w.Header().Set("Allow", allow)
	}
	writeError(w, contract.ErrMethodNotAllowed, "method not allowed", "", 0)
}

func writeAPIError(w http.ResponseWriter, err *engine.APIError) {
	if err == nil {
		return
	}
	writeError(w, err.Code, err.Message, err.Field, err.RetryAfter)
}

// decodeStrictJSON decodes a single JSON object within MaxRequestBodyBytes,
// rejecting null/non-object bodies, unknown fields and trailing data.
func decodeStrictJSON(w http.ResponseWriter, r *http.Request, dst any) bool {
	return decodeStrictJSONLimit(w, r, dst, contract.MaxRequestBodyBytes)
}

// decodeStrictJSONLimit is decodeStrictJSON with another body cap (the
// delete calls take up to contract.MaxDeleteRequestBodyBytes).
func decodeStrictJSONLimit(w http.ResponseWriter, r *http.Request, dst any, limit int64) bool {
	return decodeStrictBody(w, r, dst, limit, false)
}

// decodeOptionalStrictJSON is decodeStrictJSON for a body that may be left
// out: no body (or only white space) leaves dst as it is. Answer and
// decline take it (contract.RingRequest), so the apps' "{}" and an empty
// body both stay valid.
func decodeOptionalStrictJSON(w http.ResponseWriter, r *http.Request, dst any) bool {
	return decodeStrictBody(w, r, dst, contract.MaxRequestBodyBytes, true)
}

func decodeStrictBody(w http.ResponseWriter, r *http.Request, dst any, limit int64, optional bool) bool {
	if r.Body == nil {
		if optional {
			return true
		}
		writeError(w, contract.ErrBadRequest, "request body must be a JSON object", "", 0)
		return false
	}
	body := http.MaxBytesReader(w, r.Body, limit)
	defer body.Close()

	raw, err := io.ReadAll(body)
	if err != nil {
		var maxErr *http.MaxBytesError
		if errors.As(err, &maxErr) {
			writeError(w, contract.ErrPayloadTooLarge, fmt.Sprintf("request body exceeds %d KiB limit", limit>>10), "", 0)
			return false
		}
		writeError(w, contract.ErrBadRequest, "failed to read request body", "", 0)
		return false
	}
	trimmed := bytes.TrimSpace(raw)
	if len(trimmed) == 0 && optional {
		return true
	}
	if len(trimmed) == 0 || trimmed[0] != '{' {
		writeError(w, contract.ErrBadRequest, "request body must be a JSON object", "", 0)
		return false
	}

	dec := json.NewDecoder(bytes.NewReader(trimmed))
	dec.DisallowUnknownFields()
	if err := dec.Decode(dst); err != nil {
		writeError(w, contract.ErrBadRequest, "malformed JSON request body", "", 0)
		return false
	}
	// Ensure no second JSON value / trailing garbage follows.
	var trailing any
	if err := dec.Decode(&trailing); err != io.EOF {
		writeError(w, contract.ErrBadRequest, "unexpected trailing data in JSON request body", "", 0)
		return false
	}
	return true
}

// decodeOptionalEmptyObject accepts no body, or exactly the empty object
// {} (white space aside): anything else is 400 bad_request, as for every
// strictly decoded body, and a body past the cap 413.
func decodeOptionalEmptyObject(w http.ResponseWriter, r *http.Request) bool {
	if r.Body == nil {
		return true
	}
	body := http.MaxBytesReader(w, r.Body, contract.MaxRequestBodyBytes)
	defer body.Close()
	raw, err := io.ReadAll(body)
	if err != nil {
		var maxErr *http.MaxBytesError
		if errors.As(err, &maxErr) {
			writeError(w, contract.ErrPayloadTooLarge, "request body exceeds 8 KiB limit", "", 0)
			return false
		}
		writeError(w, contract.ErrBadRequest, "failed to read request body", "", 0)
		return false
	}
	trimmed := bytes.TrimSpace(raw)
	if len(trimmed) == 0 {
		return true
	}
	if trimmed[0] != '{' {
		writeError(w, contract.ErrBadRequest, "request body must be empty or {}", "", 0)
		return false
	}
	dec := json.NewDecoder(bytes.NewReader(trimmed))
	dec.DisallowUnknownFields()
	var none struct{}
	if err := dec.Decode(&none); err != nil {
		writeError(w, contract.ErrBadRequest, "request body must be empty or {}", "", 0)
		return false
	}
	var trailing any
	if err := dec.Decode(&trailing); err != io.EOF {
		writeError(w, contract.ErrBadRequest, "unexpected trailing data in JSON request body", "", 0)
		return false
	}
	return true
}

// discardBoundedBody checks that a bodyless request does not exceed the cap.
func discardBoundedBody(w http.ResponseWriter, r *http.Request) bool {
	if r.Body == nil {
		return true
	}
	body := http.MaxBytesReader(w, r.Body, contract.MaxRequestBodyBytes)
	defer body.Close()
	if _, err := io.Copy(io.Discard, body); err != nil {
		var maxErr *http.MaxBytesError
		if errors.As(err, &maxErr) {
			writeError(w, contract.ErrPayloadTooLarge, "request body exceeds 8 KiB limit", "", 0)
			return false
		}
	}
	return true
}

type networkAllowlist struct {
	prefixes []netip.Prefix
}

func newNetworkAllowlist(cidrs []string) (*networkAllowlist, error) {
	a := &networkAllowlist{prefixes: make([]netip.Prefix, 0, len(cidrs))}
	for _, s := range cidrs {
		p, err := netip.ParsePrefix(s)
		if err != nil {
			return nil, fmt.Errorf("invalid allowlist cidr %q: %w", s, err)
		}
		a.prefixes = append(a.prefixes, p)
	}
	return a, nil
}

func (a *networkAllowlist) contains(remoteAddr string) (string, bool) {
	host := remoteAddr
	if h, _, err := net.SplitHostPort(remoteAddr); err == nil {
		host = h
	}
	addr, err := netip.ParseAddr(host)
	if err != nil {
		return host, false
	}
	addr = addr.Unmap()
	for _, p := range a.prefixes {
		if p.Contains(addr) {
			return addr.String(), true
		}
	}
	return addr.String(), false
}

func extractBearer(r *http.Request) string {
	h := strings.TrimSpace(r.Header.Get(contract.HeaderAuthorization))
	const prefixLen = len("Bearer ")
	if len(h) < prefixLen || !strings.EqualFold(h[:prefixLen], "Bearer ") {
		return ""
	}
	return strings.TrimSpace(h[prefixLen:])
}

func requireIdempotencyKey(w http.ResponseWriter, r *http.Request) (string, bool) {
	idempKey := r.Header.Get(contract.HeaderIdempotencyKey)
	if idempKey == "" {
		writeError(w, contract.ErrIdempotencyKeyRequired, "Idempotency-Key header is required", "", 0)
		return "", false
	}
	if !contract.ValidIdempotencyKey(idempKey) {
		writeError(w, contract.ErrInvalidField, "Idempotency-Key must be a lowercase UUID", contract.HeaderIdempotencyKey, 0)
		return "", false
	}
	return idempKey, true
}
