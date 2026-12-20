package engine

import (
	"bytes"
	"unicode"
	"unicode/utf8"
)

// Fast UTF-8 folding for history search, matching contract.HistoryTextMatcher
// (contract/search.go:foldSearchText) rune for rune without allocating a []rune
// slice or doing map lookups on every character.

// historySearchChunkBytes bounds the L1-friendly scratch chunk accumulated
// across segments before running SIMD bytes.Contains. Segments are separated by
// '\n', which can never appear inside folded text or any folded query (because
// unicode.IsSpace('\n') folds newlines to ' ' or trims them).
const historySearchChunkBytes = 8 * 1024

var asciiLowerTable = func() [128]byte {
	var t [128]byte
	for i := 0; i < 128; i++ {
		if i >= 'A' && i <= 'Z' {
			t[i] = byte(i + ('a' - 'A'))
		} else {
			t[i] = byte(i)
		}
	}
	return t
}()

type latinFoldEntry struct {
	// kind:
	//   0 = whitespace (unicode.IsSpace)
	//   1 = 1 ASCII byte in b[0]
	//   2 = 2 ASCII bytes in b[0..1]
	//   3 = non-ASCII fallback (use unicode.ToLower(unicode.ToUpper(r)) + utf8.AppendRune)
	kind uint8
	b    [2]byte
}

// latinFoldTable covers U+0000..U+017F (ASCII, Latin-1 Supplement, and Latin
// Extended-A), which contains every mapped character in contract's
// searchFoldTable as well as all common European letters and spaces.
var latinFoldTable = buildLatinFoldTable()

func buildLatinFoldTable() [0x180]latinFoldEntry {
	groups := []struct{ from, to string }{
		{"àáâãäåāăą", "a"},
		{"æ", "ae"},
		{"çćĉċč", "c"},
		{"ðďđ", "d"},
		{"èéêëēĕėęě", "e"},
		{"ĝğġģ", "g"},
		{"ĥħ", "h"},
		{"ìíîïĩīĭį", "i"},
		{"ĳ", "ij"},
		{"ĵ", "j"},
		{"ķ", "k"},
		{"ĺļľŀł", "l"},
		{"ñńņň", "n"},
		{"òóôõöøōŏő", "o"},
		{"œ", "oe"},
		{"ŕŗř", "r"},
		{"śŝşš", "s"},
		{"ß", "ss"},
		{"ţťŧ", "t"},
		{"þ", "th"},
		{"ùúûüũūŭůűų", "u"},
		{"ŵ", "w"},
		{"ýÿŷ", "y"},
		{"źżž", "z"},
	}
	mapped := make(map[rune]string, 128)
	for _, g := range groups {
		for _, r := range g.from {
			mapped[r] = g.to
		}
	}

	var tbl [0x180]latinFoldEntry
	for r := rune(0); r < 0x180; r++ {
		if unicode.IsSpace(r) {
			tbl[r] = latinFoldEntry{kind: 0}
			continue
		}
		f := unicode.ToLower(unicode.ToUpper(r))
		if m, ok := mapped[f]; ok {
			switch len(m) {
			case 1:
				tbl[r] = latinFoldEntry{kind: 1, b: [2]byte{m[0]}}
			case 2:
				tbl[r] = latinFoldEntry{kind: 2, b: [2]byte{m[0], m[1]}}
			default:
				panic("unexpected fold length")
			}
			continue
		}
		if f < 0x80 {
			tbl[r] = latinFoldEntry{kind: 1, b: [2]byte{byte(f)}}
		} else {
			tbl[r] = latinFoldEntry{kind: 3}
		}
	}
	return tbl
}

// growBytesClearing ensures dst has room for at least extra more bytes,
// zeroing any replaced backing array so folded text does not linger on the heap.
func growBytesClearing(dst []byte, extra int) []byte {
	if cap(dst)-len(dst) >= extra {
		return dst
	}
	newCap := max(cap(dst)*2, len(dst)+extra)
	grown := make([]byte, len(dst), newCap)
	copy(grown, dst)
	clear(dst[:cap(dst)])
	return grown
}

// appendFoldedBytes appends the folded UTF-8 form of src to dst, producing the
// exact same sequence of runes as contract's foldSearchText(string(src)).
func appendFoldedBytes(dst, src []byte) []byte {
	if len(src) == 0 {
		return dst
	}
	// Pre-grow so ASCII writes (<= 1 output byte per input byte) never reallocate.
	if cap(dst)-len(dst) < len(src)+1 {
		dst = growBytesClearing(dst, len(src)+1)
	}
	out := dst[:cap(dst)]
	start := len(dst)
	n := start
	space := false
	i := 0
	for i < len(src) {
		c := src[i]
		if c > ' ' && c < 0x80 {
			if space && n > start {
				out[n] = ' '
				n++
			}
			space = false
			out[n] = asciiLowerTable[c]
			n++
			i++
			// Fast inner run for contiguous printable ASCII characters.
			for i < len(src) {
				c = src[i]
				if c <= ' ' || c >= 0x80 {
					break
				}
				out[n] = asciiLowerTable[c]
				n++
				i++
			}
			continue
		}
		if c == ' ' {
			space = true
			i++
			continue
		}
		if c < 0x80 {
			i++
			if c >= '\t' && c <= '\r' {
				space = true
				continue
			}
			if space && n > start {
				out[n] = ' '
				n++
			}
			space = false
			out[n] = c
			n++
			continue
		}
		r, size := utf8.DecodeRune(src[i:])
		i += size
		if r < 0x180 {
			e := latinFoldTable[r]
			switch e.kind {
			case 0:
				space = true
				continue
			case 1:
				if space && n > start {
					out[n] = ' '
					n++
				}
				space = false
				out[n] = e.b[0]
				n++
				continue
			case 2:
				if space && n > start {
					out[n] = ' '
					n++
				}
				space = false
				out[n] = e.b[0]
				out[n+1] = e.b[1]
				n += 2
				continue
			}
		}
		if unicode.IsSpace(r) {
			space = true
			continue
		}
		if r >= 0x0300 && r <= 0x036f {
			continue
		}
		dst = out[:n]
		// Reserve room for space + up to 4-byte UTF-8 rune plus remaining bytes.
		if need := len(src) - i + 6; cap(dst)-len(dst) < need {
			dst = growBytesClearing(dst, need)
		}
		if space && len(dst) > start {
			dst = append(dst, ' ')
		}
		space = false
		r = unicode.ToLower(unicode.ToUpper(r))
		if r < 0x180 {
			e := latinFoldTable[r]
			switch e.kind {
			case 1:
				dst = append(dst, e.b[0])
			case 2:
				dst = append(dst, e.b[0], e.b[1])
			default:
				dst = utf8.AppendRune(dst, r)
			}
		} else {
			dst = utf8.AppendRune(dst, r)
		}
		out = dst[:cap(dst)]
		n = len(dst)
	}
	return out[:n]
}

// appendFoldedString is appendFoldedBytes for a string without converting the
// input string to a temporary []byte.
func appendFoldedString(dst []byte, src string) []byte {
	if len(src) == 0 {
		return dst
	}
	if cap(dst)-len(dst) < len(src)+1 {
		dst = growBytesClearing(dst, len(src)+1)
	}
	out := dst[:cap(dst)]
	start := len(dst)
	n := start
	space := false
	i := 0
	for i < len(src) {
		c := src[i]
		if c > ' ' && c < 0x80 {
			if space && n > start {
				out[n] = ' '
				n++
			}
			space = false
			out[n] = asciiLowerTable[c]
			n++
			i++
			for i < len(src) {
				c = src[i]
				if c <= ' ' || c >= 0x80 {
					break
				}
				out[n] = asciiLowerTable[c]
				n++
				i++
			}
			continue
		}
		if c == ' ' {
			space = true
			i++
			continue
		}
		if c < 0x80 {
			i++
			if c >= '\t' && c <= '\r' {
				space = true
				continue
			}
			if space && n > start {
				out[n] = ' '
				n++
			}
			space = false
			out[n] = c
			n++
			continue
		}
		r, size := utf8.DecodeRuneInString(src[i:])
		i += size
		if r < 0x180 {
			e := latinFoldTable[r]
			switch e.kind {
			case 0:
				space = true
				continue
			case 1:
				if space && n > start {
					out[n] = ' '
					n++
				}
				space = false
				out[n] = e.b[0]
				n++
				continue
			case 2:
				if space && n > start {
					out[n] = ' '
					n++
				}
				space = false
				out[n] = e.b[0]
				out[n+1] = e.b[1]
				n += 2
				continue
			}
		}
		if unicode.IsSpace(r) {
			space = true
			continue
		}
		if r >= 0x0300 && r <= 0x036f {
			continue
		}
		dst = out[:n]
		// Reserve room for space + up to 4-byte UTF-8 rune plus remaining bytes.
		if need := len(src) - i + 6; cap(dst)-len(dst) < need {
			dst = growBytesClearing(dst, need)
		}
		if space && len(dst) > start {
			dst = append(dst, ' ')
		}
		space = false
		r = unicode.ToLower(unicode.ToUpper(r))
		if r < 0x180 {
			e := latinFoldTable[r]
			switch e.kind {
			case 1:
				dst = append(dst, e.b[0])
			case 2:
				dst = append(dst, e.b[0], e.b[1])
			default:
				dst = utf8.AppendRune(dst, r)
			}
		} else {
			dst = utf8.AppendRune(dst, r)
		}
		out = dst[:cap(dst)]
		n = len(dst)
	}
	return out[:n]
}

// historyFoldMatcher matches a folded UTF-8 query against strings or streamed
// transcript fields using a bounded reusable scratch buffer. Not safe for
// concurrent use; allocate one per search.
type historyFoldMatcher struct {
	q       []byte
	scratch []byte
}

func newHistoryFoldMatcher(query string) historyFoldMatcher {
	return historyFoldMatcher{
		q:       appendFoldedString(nil, query),
		scratch: make([]byte, 0, historySearchChunkBytes+512),
	}
}

func (m *historyFoldMatcher) matchString(text string) bool {
	if len(m.q) == 0 || text == "" {
		return false
	}
	m.scratch = appendFoldedString(m.scratch[:0], text)
	found := bytes.Contains(m.scratch, m.q)
	m.scratch = m.scratch[:0]
	return found
}

func (m *historyFoldMatcher) reset() {
	clear(m.scratch)
	m.scratch = m.scratch[:0]
}

func (m *historyFoldMatcher) clearScratch() {
	clear(m.scratch[:cap(m.scratch)])
	m.scratch = m.scratch[:0]
}

// clear zeroes and releases the query and scratch buffers when a search ends.
func (m *historyFoldMatcher) clear() {
	clear(m.q[:cap(m.q)])
	clear(m.scratch[:cap(m.scratch)])
	m.q = nil
	m.scratch = nil
}

// feedField appends a folded transcript field to the chunk buffer and checks
// for a match whenever the chunk reaches historySearchChunkBytes.
func (m *historyFoldMatcher) feedField(text []byte) bool {
	if len(m.q) == 0 || len(text) == 0 {
		return false
	}
	if len(m.scratch) > 0 {
		m.scratch = growBytesClearing(m.scratch, 1)
		m.scratch = append(m.scratch, '\n')
	}
	prevLen := len(m.scratch)
	m.scratch = appendFoldedBytes(m.scratch, text)
	if len(m.scratch) == prevLen && prevLen > 0 {
		// Field folded to empty (only whitespace/combining marks); drop the separator.
		m.scratch = m.scratch[:prevLen-1]
		return false
	}
	if len(m.scratch) >= historySearchChunkBytes {
		found := bytes.Contains(m.scratch, m.q)
		m.scratch = m.scratch[:0]
		return found
	}
	return false
}

// flush checks any remaining buffered folded fields and clears the scratch buffer.
func (m *historyFoldMatcher) flush() bool {
	if len(m.scratch) == 0 || len(m.q) == 0 {
		m.scratch = m.scratch[:0]
		return false
	}
	found := bytes.Contains(m.scratch, m.q)
	m.scratch = m.scratch[:0]
	return found
}
