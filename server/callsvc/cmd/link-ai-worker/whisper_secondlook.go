package main

import (
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

// Bounds on the second decode, so it never threatens the job's lease.
const (
	secondLookMaxWindows = 12
	secondLookMaxAudio   = 3 * time.Minute // all windows together
	secondLookMaxWindow  = 28 * time.Second
	secondLookPadMS      = 300
	secondLookMergeGapMS = 500
	secondLookMaxRun     = 4 * time.Minute
	secondLookMinLeft    = 90 * time.Second // skip when less is left
	secondLookBeam       = 8
)

type lookWindow struct {
	StartMS, EndMS int64
	Segs           []*speechSegment
}

// secondLookWindows groups the segments with doubtful details into padded
// windows of at most secondLookMaxWindow, within the count and audio bounds.
func secondLookWindows(segs []*speechSegment) []lookWindow {
	var wins []lookWindow
	var total int64
	maxWin := secondLookMaxWindow.Milliseconds()
	for _, seg := range segs {
		if !segmentNeedsSecondLook(seg) {
			continue
		}
		start := max(seg.StartMS-secondLookPadMS, 0)
		end := seg.EndMS + secondLookPadMS
		if end-start > maxWin || end <= start {
			continue // longer than one Whisper window: not worth it
		}
		if n := len(wins); n > 0 {
			last := &wins[n-1]
			if start <= last.EndMS+secondLookMergeGapMS && end-last.StartMS <= maxWin {
				extra := max(end, last.EndMS) - last.EndMS
				if total+extra > secondLookMaxAudio.Milliseconds() {
					break
				}
				total += extra
				last.EndMS = max(end, last.EndMS)
				last.Segs = append(last.Segs, seg)
				continue
			}
		}
		if len(wins) == secondLookMaxWindows || total+(end-start) > secondLookMaxAudio.Milliseconds() {
			break
		}
		wins = append(wins, lookWindow{StartMS: start, EndMS: end, Segs: []*speechSegment{seg}})
		total += end - start
	}
	return wins
}

// secondLook decodes each window again on its own, with a wider beam and,
// when whisper-cli can read it privately, the call's spelling hints as its
// prompt. Every failure leaves the first pass and its marks as they are.
func (w *whisperRunner) secondLook(ctx context.Context, track contract.WorkerTrack, wavPath, jobDir, lang string, segs []*speechSegment) {
	if !contract.ValidWorkerLanguage(lang) {
		lang = "nl"
	}
	wins := secondLookWindows(segs)
	if len(wins) == 0 {
		return
	}
	budget := secondLookMaxRun
	if deadline, ok := ctx.Deadline(); ok {
		left := time.Until(deadline)
		if left < secondLookMinLeft {
			return
		}
		budget = min(budget, left-30*time.Second)
	}
	runCtx, cancel := context.WithTimeout(ctx, budget)
	defer cancel()

	dir := filepath.Join(jobDir, "whisper-"+string(track)+"-check")
	if err := os.Mkdir(dir, 0o700); err != nil {
		return
	}
	defer os.RemoveAll(dir)

	wav, err := openPCMWAV(wavPath)
	if err != nil {
		return
	}
	defer wav.Close()

	args := []string{
		"-m", w.ModelPath,
		"-l", lang,
		"-t", strconv.Itoa(w.threads()),
		"-bs", strconv.Itoa(max(secondLookBeam, w.beam())),
		"-ojf",
		"-np",
	}
	if path := w.promptFile(runCtx, filepath.Join(dir, "hints.txt"), segs); path != "" {
		args = append(args, "--prompt-file", path)
	}
	outs := make([]string, len(wins))
	for i, win := range wins {
		in := filepath.Join(dir, fmt.Sprintf("w%02d.wav", i))
		if err := wav.cut(in, win.StartMS, win.EndMS); err != nil {
			return
		}
		outs[i] = filepath.Join(dir, fmt.Sprintf("w%02d", i))
		args = append(args, "-f", in, "-of", outs[i])
	}

	cmd := exec.CommandContext(runCtx, w.BinPath, args...)
	cmd.Stdin = nil
	var stdout, stderr cappedBuffer // never logged
	stdout.max = 16 << 10
	stderr.max = 16 << 10
	cmd.Stdout = &stdout
	cmd.Stderr = &stderr
	configureSubprocess(cmd)
	if err := cmd.Run(); err != nil {
		return
	}

	for i, win := range wins {
		raw, err := os.ReadFile(outs[i] + ".json")
		if err != nil {
			continue
		}
		again, _, err := decodeWhisperDoc(raw, lang)
		if err != nil {
			continue
		}
		var words []*speechWord
		for _, s := range again {
			words = append(words, s.Words...)
		}
		applySecondLook(win.Segs, words)
	}
}

// pcmWAV is an open 16-bit PCM WAV file, for cutting windows out of it.
type pcmWAV struct {
	f          *os.File
	fmtChunk   []byte
	dataOff    int64
	dataLen    int64
	byteRate   int64
	blockAlign int64
}

func (p *pcmWAV) Close() error { return p.f.Close() }

// openPCMWAV reads the RIFF chunks of an uncompressed PCM WAV file.
func openPCMWAV(path string) (*pcmWAV, error) {
	f, err := os.Open(path)
	if err != nil {
		return nil, err
	}
	p, err := readPCMWAV(f)
	if err != nil {
		_ = f.Close()
		return nil, err
	}
	return p, nil
}

func readPCMWAV(f *os.File) (*pcmWAV, error) {
	info, err := f.Stat()
	if err != nil {
		return nil, err
	}
	size := info.Size()
	var hdr [12]byte
	if _, err := f.ReadAt(hdr[:], 0); err != nil {
		return nil, errors.New("short wav")
	}
	if string(hdr[0:4]) != "RIFF" || string(hdr[8:12]) != "WAVE" {
		return nil, errors.New("not a wav")
	}
	p := &pcmWAV{f: f}
	off := int64(12)
	for off+8 <= size {
		var ch [8]byte
		if _, err := f.ReadAt(ch[:], off); err != nil {
			return nil, errors.New("bad wav chunk")
		}
		id := string(ch[0:4])
		n := int64(binary.LittleEndian.Uint32(ch[4:8]))
		body := off + 8
		switch id {
		case "fmt ":
			if n < 16 || n > 1024 || body+n > size {
				return nil, errors.New("bad wav format")
			}
			p.fmtChunk = make([]byte, n)
			if _, err := f.ReadAt(p.fmtChunk, body); err != nil {
				return nil, errors.New("bad wav format")
			}
			format := binary.LittleEndian.Uint16(p.fmtChunk[0:2])
			bits := binary.LittleEndian.Uint16(p.fmtChunk[14:16])
			if (format != 1 && format != 0xFFFE) || bits != 16 {
				return nil, errors.New("wav is not 16-bit pcm")
			}
			p.byteRate = int64(binary.LittleEndian.Uint32(p.fmtChunk[8:12]))
			p.blockAlign = int64(binary.LittleEndian.Uint16(p.fmtChunk[12:14]))
		case "data":
			if p.fmtChunk == nil {
				return nil, errors.New("wav data before format")
			}
			// Streamed WAVs can carry a wrong (or 0xFFFFFFFF) length.
			if n == 0 || body+n > size {
				n = size - body
			}
			p.dataOff, p.dataLen = body, n
			if p.byteRate <= 0 || p.blockAlign <= 0 {
				return nil, errors.New("bad wav format")
			}
			return p, nil
		}
		off = body + n + n%2
	}
	return nil, errors.New("wav has no data")
}

// cut writes the audio from startMS to endMS as a new private WAV file.
func (p *pcmWAV) cut(path string, startMS, endMS int64) error {
	align := func(ms int64) int64 {
		b := ms * p.byteRate / 1000
		b -= b % p.blockAlign
		return min(max(b, 0), p.dataLen-p.dataLen%p.blockAlign)
	}
	from, to := align(startMS), align(endMS)
	if to <= from {
		return errors.New("empty window")
	}
	n := to - from
	out, err := os.OpenFile(path, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o600)
	if err != nil {
		return err
	}
	head := make([]byte, 0, 20+len(p.fmtChunk)+8)
	head = append(head, "RIFF"...)
	head = binary.LittleEndian.AppendUint32(head, uint32(4+8+len(p.fmtChunk)+8+int(n)))
	head = append(head, "WAVEfmt "...)
	head = binary.LittleEndian.AppendUint32(head, uint32(len(p.fmtChunk)))
	head = append(head, p.fmtChunk...)
	head = append(head, "data"...)
	head = binary.LittleEndian.AppendUint32(head, uint32(n))
	if _, err := out.Write(head); err != nil {
		_ = out.Close()
		return err
	}
	if _, err := io.Copy(out, io.NewSectionReader(p.f, p.dataOff+from, n)); err != nil {
		_ = out.Close()
		return err
	}
	return out.Close()
}
