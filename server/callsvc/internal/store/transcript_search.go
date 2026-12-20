package store

import (
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"os"
	"unicode/utf8"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

// initialTranscriptReadBuf is the starting size of TranscriptSearchBuf.raw.
// Most transcript files fit in one read without calling f.Stat() per file.
const initialTranscriptReadBuf = 32 * 1024

// canonicalStrClass classifies bytes inside a JSON string in the canonical fast path:
//
//	0 = safe printable ASCII
//	1 = '"'
//	2 = '\\'
//	3 = non-ASCII (>= 0x80)
//	4 = control (< 0x20)
var canonicalStrClass = func() [256]uint8 {
	var t [256]uint8
	for i := 0; i < 0x20; i++ {
		t[i] = 4
	}
	t['"'] = 1
	t['\\'] = 2
	for i := 0x80; i < 256; i++ {
		t[i] = 3
	}
	return t
}()

// TranscriptSearchBuf holds reusable scratch buffers for reading and scanning
// transcript files without per-call heap allocations. It is not safe for
// concurrent use; allocate one per search and Clear it when the search ends.
type TranscriptSearchBuf struct {
	raw   []byte
	unesc []byte
}

// Clear zeroes and releases the scratch buffers so transcript bytes do not
// linger in heap memory after a search returns.
func (b *TranscriptSearchBuf) Clear() {
	clear(b.raw[:cap(b.raw)])
	clear(b.unesc[:cap(b.unesc)])
	b.raw = nil
	b.unesc = nil
}

// growClearing ensures b has room for at least need more bytes, zeroing any
// replaced backing array so transcript bytes do not linger on the heap.
func growClearing(b []byte, need, minCap int) []byte {
	if cap(b)-len(b) >= need {
		return b
	}
	newCap := max(cap(b)*2, len(b)+need, minCap)
	grown := make([]byte, len(b), newCap)
	copy(grown, b)
	clear(b[:cap(b)])
	return grown
}

// ReadRaw reads a call's raw transcript JSON into buf (when non-nil), returning
// the bytes for this call. For MemoryTranscripts the returned slice aliases the
// immutable stored buffer and must not be modified by the caller. For disk
// files, the returned slice aliases buf.raw and stays valid until the next
// ReadRaw call on the same buf.
//
// Like Read, ReadRaw returns ErrNoTranscript when the call has no file or id
// is invalid.
func (t *TranscriptFiles) ReadRaw(id contract.CallID, buf *TranscriptSearchBuf) ([]byte, error) {
	if t.mem != nil {
		t.mu.Lock()
		b, ok := t.mem[id]
		t.mu.Unlock()
		if !ok {
			return nil, ErrNoTranscript
		}
		return b, nil
	}
	path, err := t.path(id)
	if err != nil {
		return nil, ErrNoTranscript
	}
	f, err := os.Open(path)
	if errors.Is(err, fs.ErrNotExist) {
		return nil, ErrNoTranscript
	}
	if err != nil {
		return nil, fmt.Errorf("read transcript: %w", err)
	}
	defer f.Close()

	var dst []byte
	if buf != nil {
		dst = buf.raw[:0]
	}
	if cap(dst) < initialTranscriptReadBuf {
		if cap(dst) > 0 {
			clear(dst[:cap(dst)])
		}
		dst = make([]byte, 0, initialTranscriptReadBuf)
		if buf != nil {
			buf.raw = dst
		}
	}
	for {
		if len(dst) == cap(dst) {
			dst = growClearing(dst, 1, initialTranscriptReadBuf)
			if buf != nil {
				buf.raw = dst
			}
		}
		n, rerr := f.Read(dst[len(dst):cap(dst)])
		dst = dst[:len(dst)+n]
		if rerr == io.EOF {
			break
		}
		if rerr != nil {
			clear(dst[:cap(dst)])
			if buf != nil {
				buf.raw = dst[:0]
			}
			return nil, fmt.Errorf("read transcript: %w", rerr)
		}
	}
	if buf != nil {
		buf.raw = dst
	}
	return dst, nil
}

// ScanTranscriptJSON validates a raw transcript JSON document (matching Read's
// JSON and call_id checks) and calls fn on each searchable text field: summary,
// every segments[].text, and every assistant_part[].text.
//
// Canonical files produced by TranscriptFiles.Write take a fast zero-reflection
// path that checks every field's JSON type and UTF-8 validity. Any other shape,
// escape, invalid UTF-8, duplicate key, or error resets the caller's state
// (when reset is non-nil) and falls back to encoding/json so decoding matches
// TranscriptFiles.Read exactly.
//
// The byte slice passed to fn is only valid for the duration of that call. If
// fn returns true, fn is not invoked for remaining fields, though validation
// still completes before returning (true, nil).
func ScanTranscriptJSON(id contract.CallID, data []byte, buf *TranscriptSearchBuf, reset func(), fn func(text []byte) bool) (bool, error) {
	if buf == nil {
		var localBuf TranscriptSearchBuf
		defer localBuf.Clear()
		buf = &localBuf
	}
	sc := canonicalTranscriptScanner{
		id:   string(id),
		data: data,
		buf:  buf,
		fn:   fn,
	}
	if matched, ok := sc.scan(); ok {
		return matched, nil
	}
	if cap(buf.unesc) > 0 {
		clear(buf.unesc[:cap(buf.unesc)])
		buf.unesc = buf.unesc[:0]
	}
	if reset != nil {
		reset()
	}
	return scanTranscriptJSONFallback(id, data, buf, fn)
}

func scanTranscriptJSONFallback(id contract.CallID, data []byte, buf *TranscriptSearchBuf, fn func(text []byte) bool) (bool, error) {
	var rec TranscriptRecord
	if err := json.Unmarshal(data, &rec); err != nil {
		return false, fmt.Errorf("decode transcript: %w", err)
	}
	if rec.CallID != id {
		return false, fmt.Errorf("decode transcript: call id does not match its file")
	}
	feed := func(s string) bool {
		if s == "" {
			return false
		}
		buf.unesc = growClearing(buf.unesc[:0], len(s), 256)
		buf.unesc = append(buf.unesc, s...)
		return fn(buf.unesc)
	}
	if feed(rec.Summary) {
		return true, nil
	}
	for _, s := range rec.Segments {
		if feed(s.Text) {
			return true, nil
		}
	}
	for _, s := range rec.AssistantPart {
		if feed(s.Text) {
			return true, nil
		}
	}
	return false, nil
}

// canonicalTranscriptScanner parses the compact JSON layout emitted by
// json.Marshal(&TranscriptRecord{}) (plus the trailing newline Write adds).
// Returning ok=false delegates the whole document to encoding/json.
type canonicalTranscriptScanner struct {
	id      string
	data    []byte
	pos     int
	buf     *TranscriptSearchBuf
	fn      func([]byte) bool
	matched bool
}

func (s *canonicalTranscriptScanner) scan() (matched bool, ok bool) {
	if !s.consumeByte('{') {
		return false, false
	}
	s.consume(`"editable":true,`)
	s.consume(`"summary_pending":true,`)

	if !s.consume(`"call_id":`) {
		return false, false
	}
	callID, ok := s.readString()
	if !ok || string(callID) != s.id || !s.consumeByte(',') {
		return false, false
	}
	if !s.consume(`"state":`) || !s.skipASCIIString() || !s.consumeByte(',') {
		return false, false
	}
	if s.consume(`"language":`) {
		if !s.skipASCIIString() || !s.consumeByte(',') {
			return false, false
		}
	}
	if s.consume(`"summary":`) {
		val, ok := s.readString()
		if !ok || !s.consumeByte(',') {
			return false, false
		}
		if len(val) > 0 && !s.matched && s.fn(val) {
			s.matched = true
		}
	}
	if !s.consume(`"segments":`) || !s.scanSegments() {
		return false, false
	}
	if !s.consume(`,"models":{"stt":`) || !s.skipASCIIString() {
		return false, false
	}
	if s.consume(`,"llm":`) {
		if !s.skipASCIIString() {
			return false, false
		}
	}
	if !s.consumeByte('}') {
		return false, false
	}
	if s.consume(`,"assistant_part":`) {
		if !s.scanSegments() {
			return false, false
		}
	}
	if !s.consumeByte('}') {
		return false, false
	}
	if s.pos < len(s.data) && s.data[s.pos] == '\n' {
		s.pos++
	}
	if s.pos != len(s.data) {
		return false, false
	}
	return s.matched, true
}

func (s *canonicalTranscriptScanner) scanSegments() bool {
	if !s.consumeByte('[') {
		return false
	}
	if s.consumeByte(']') {
		return true
	}
	for {
		if !s.consume(`{"speaker":`) || !s.skipASCIIString() {
			return false
		}
		if !s.consume(`,"start_ms":`) || !s.skipNonNegInt64() {
			return false
		}
		if !s.consume(`,"end_ms":`) || !s.skipNonNegInt64() {
			return false
		}
		if !s.consume(`,"text":`) {
			return false
		}
		val, ok := s.readString()
		if !ok || !s.consumeByte('}') {
			return false
		}
		if len(val) > 0 && !s.matched && s.fn(val) {
			s.matched = true
		}
		if s.consumeByte(',') {
			continue
		}
		return s.consumeByte(']')
	}
}

func (s *canonicalTranscriptScanner) consumeByte(b byte) bool {
	if s.pos < len(s.data) && s.data[s.pos] == b {
		s.pos++
		return true
	}
	return false
}

func (s *canonicalTranscriptScanner) consume(lit string) bool {
	end := s.pos + len(lit)
	if end <= len(s.data) && string(s.data[s.pos:end]) == lit {
		s.pos = end
		return true
	}
	return false
}

// skipASCIIString advances past a plain unescaped printable ASCII JSON string.
func (s *canonicalTranscriptScanner) skipASCIIString() bool {
	data := s.data
	i := s.pos
	if i >= len(data) || data[i] != '"' {
		return false
	}
	i++
	for i < len(data) && canonicalStrClass[data[i]] == 0 {
		i++
	}
	if i >= len(data) || data[i] != '"' {
		return false
	}
	s.pos = i + 1
	return true
}

// skipNonNegInt64 advances past a canonical non-negative JSON integer of at
// most 18 digits (always within int64 range). Anything else falls back.
func (s *canonicalTranscriptScanner) skipNonNegInt64() bool {
	data := s.data
	i := s.pos
	if i >= len(data) {
		return false
	}
	c := data[i]
	if c == '0' {
		s.pos = i + 1
		return true
	}
	if c < '1' || c > '9' {
		return false
	}
	start := i
	i++
	for i < len(data) && data[i] >= '0' && data[i] <= '9' {
		i++
	}
	if i-start > 18 {
		return false
	}
	s.pos = i
	return true
}

// readString reads a valid UTF-8 JSON string without \uXXXX escapes.
// Unescaped strings return a zero-copy subslice of s.data.
func (s *canonicalTranscriptScanner) readString() ([]byte, bool) {
	data := s.data
	start := s.pos
	if start >= len(data) || data[start] != '"' {
		return nil, false
	}
	i := start + 1
	firstNonASCII := -1
	for {
		for i < len(data) && canonicalStrClass[data[i]] == 0 {
			i++
		}
		if i >= len(data) {
			return nil, false
		}
		switch canonicalStrClass[data[i]] {
		case 1: // '"'
			if firstNonASCII >= 0 && !utf8.Valid(data[firstNonASCII:i]) {
				return nil, false
			}
			s.pos = i + 1
			return data[start+1 : i], true
		case 2: // '\\'
			return s.readEscapedString(start+1, i, firstNonASCII >= 0)
		case 3: // non-ASCII (>= 0x80)
			if firstNonASCII < 0 {
				firstNonASCII = i
			}
			i++
		default: // control (< 0x20)
			return nil, false
		}
	}
}

func (s *canonicalTranscriptScanner) readEscapedString(contentStart, firstSlash int, nonASCII bool) ([]byte, bool) {
	data := s.data
	dst := growClearing(s.buf.unesc[:0], firstSlash-contentStart+16, 256)
	dst = append(dst, data[contentStart:firstSlash]...)
	i := firstSlash
scan:
	for i < len(data) {
		c := data[i]
		if c == '"' {
			if nonASCII && !utf8.Valid(dst) {
				break
			}
			s.pos = i + 1
			s.buf.unesc = dst
			return dst, true
		}
		if c < 0x20 {
			break
		}
		if c != '\\' {
			if c >= 0x80 {
				nonASCII = true
			}
			dst = growClearing(dst, 1, 256)
			dst = append(dst, c)
			i++
			continue
		}
		i++
		if i >= len(data) {
			break
		}
		var unesc byte
		switch data[i] {
		case '"', '\\', '/':
			unesc = data[i]
		case 'b':
			unesc = '\b'
		case 'f':
			unesc = '\f'
		case 'n':
			unesc = '\n'
		case 'r':
			unesc = '\r'
		case 't':
			unesc = '\t'
		default:
			break scan
		}
		dst = growClearing(dst, 1, 256)
		dst = append(dst, unesc)
		i++
	}
	clear(dst[:cap(dst)])
	s.buf.unesc = dst[:0]
	return nil, false
}
