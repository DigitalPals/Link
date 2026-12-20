package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/binary"
	"encoding/json"
	"errors"
	"image"
	"image/color"
	"image/jpeg"
	"image/png"
	"io"
	"math/rand/v2"
	"net/http"
	"strconv"
	"sync"
	"testing"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"go.mau.fi/whatsmeow"
	"go.mau.fi/whatsmeow/proto/waCommon"
	"go.mau.fi/whatsmeow/proto/waE2E"
	"go.mau.fi/whatsmeow/proto/waHistorySync"
	"go.mau.fi/whatsmeow/proto/waWeb"
	"go.mau.fi/whatsmeow/types"
	"go.mau.fi/whatsmeow/types/events"
	"go.mau.fi/whatsmeow/util/cbcutil"
	"google.golang.org/protobuf/proto"
)

// ---------------------------------------------------------------------------
// A fake WhatsApp media server for linkFake. Every picture is generated.

type fakePhotoSend struct {
	to    types.JID
	id    types.MessageID
	p     outgoingPhoto
	timer disappearing
}

type fakePhotoMedia struct {
	mu        sync.Mutex
	blobs     map[string][]byte
	errs      map[string]error
	uploadErr error
	downloads int
	uploads   [][]byte
	sends     []fakePhotoSend
	// onDownload runs inside a download (a slow one).
	onDownload func()
}

func newFakePhotoMedia() *fakePhotoMedia {
	return &fakePhotoMedia{blobs: map[string][]byte{}, errs: map[string]error{}}
}

var (
	fakeMediaMu sync.Mutex
	fakeMediaOf = map[*linkFake]*fakePhotoMedia{}
)

func (f *linkFake) media() *fakePhotoMedia {
	fakeMediaMu.Lock()
	defer fakeMediaMu.Unlock()
	m := fakeMediaOf[f]
	if m == nil {
		m = newFakePhotoMedia()
		fakeMediaOf[f] = m
	}
	return m
}

var _ waPhotoClient = (*linkFake)(nil)

func (f *linkFake) DownloadPhoto(_ context.Context, ref ProtocolPhotoRef) ([]byte, error) {
	m := f.media()
	m.mu.Lock()
	m.downloads++
	hook := m.onDownload
	blob, ok := m.blobs[ref.DirectPath]
	err := m.errs[ref.DirectPath]
	m.mu.Unlock()
	if hook != nil {
		hook()
	}
	switch {
	case err != nil:
		return nil, err
	case !ok:
		return nil, whatsmeow.ErrMediaDownloadFailedWith404
	}
	if sum := sha256.Sum256(blob); !bytes.Equal(sum[:], ref.FileSHA256) {
		return nil, whatsmeow.ErrInvalidMediaSHA256
	}
	return append([]byte(nil), blob...), nil
}

func (f *linkFake) UploadPhoto(_ context.Context, data []byte) (whatsmeow.UploadResponse, error) {
	m := f.media()
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.uploadErr != nil {
		return whatsmeow.UploadResponse{}, m.uploadErr
	}
	m.uploads = append(m.uploads, append([]byte(nil), data...))
	path := "/v/t62.7118-24/upload-" + strconv.Itoa(len(m.uploads)) + "?ccb=1"
	m.blobs[path] = append([]byte(nil), data...)
	sum := sha256.Sum256(data)
	enc := sha256.Sum256(append([]byte("enc"), data...))
	return whatsmeow.UploadResponse{
		URL: "https://media.invalid" + path, DirectPath: path, MediaKey: bytes.Repeat([]byte{byte(len(m.uploads))}, 32),
		FileSHA256: sum[:], FileEncSHA256: enc[:], FileLength: uint64(len(data)),
	}, nil
}

func (f *linkFake) SendPhotoMessage(_ context.Context, to types.JID, id types.MessageID, p outgoingPhoto, timer disappearing) (whatsmeow.SendResponse, error) {
	m := f.media()
	m.mu.Lock()
	m.sends = append(m.sends, fakePhotoSend{to: to, id: id, p: p, timer: timer})
	m.mu.Unlock()
	return whatsmeow.SendResponse{ID: id, Chat: to, Sender: f.GetJID().ToNonAD(), Timestamp: time.Now()}, nil
}

func (m *fakePhotoMedia) counts() (downloads, uploads, sends int) {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.downloads, len(m.uploads), len(m.sends)
}

// host puts a picture on the fake server and answers its reference.
func (m *fakePhotoMedia) host(name string, blob []byte, mime string) *waE2E.ImageMessage {
	m.mu.Lock()
	defer m.mu.Unlock()
	path := "/v/t62.7118-24/" + name + "?ccb=1"
	m.blobs[path] = blob
	sum := sha256.Sum256(blob)
	enc := sha256.Sum256(append([]byte("enc"), blob...))
	return &waE2E.ImageMessage{
		DirectPath: proto.String(path), MediaKey: bytes.Repeat([]byte{7}, 32), FileSHA256: sum[:], FileEncSHA256: enc[:],
		FileLength: proto.Uint64(uint64(len(blob))), Mimetype: proto.String(mime),
	}
}

func photoEvent(id string, src types.MessageSource, at time.Time, img *waE2E.ImageMessage, caption string) *events.Message {
	img = proto.Clone(img).(*waE2E.ImageMessage)
	if caption != "" {
		img.Caption = proto.String(caption)
	}
	return &events.Message{Info: types.MessageInfo{MessageSource: src, ID: types.MessageID(id), Timestamp: at}, Message: &waE2E.Message{ImageMessage: img}}
}

func photoHarness(t *testing.T, opts harnessOpts) (*harness, *fakePhotoMedia) {
	t.Helper()
	media := newFakePhotoMedia()
	setup := opts.setup
	opts.setup = func(f *linkFake) {
		fakeMediaMu.Lock()
		fakeMediaOf[f] = media
		fakeMediaMu.Unlock()
		if setup != nil {
			setup(f)
		}
	}
	return newHarness(t, opts), media
}

// ---------------------------------------------------------------------------
// Generated pictures

// testPicture is a gradient, with noise when noisy (which compresses
// badly, for large files).
func testPicture(w, h int, noisy bool) *image.RGBA {
	img := image.NewRGBA(image.Rect(0, 0, w, h))
	r := rand.New(rand.NewPCG(1, 2))
	for y := range h {
		for x := range w {
			c := color.RGBA{uint8(x * 255 / max(w, 1)), uint8(y * 255 / max(h, 1)), 128, 255}
			if noisy {
				c.R, c.G, c.B = uint8(r.IntN(256)), uint8(r.IntN(256)), uint8(r.IntN(256))
			}
			img.SetRGBA(x, y, c)
		}
	}
	return img
}

func encodeJPEG(t *testing.T, img image.Image, q int) []byte {
	t.Helper()
	var b bytes.Buffer
	if err := jpeg.Encode(&b, img, &jpeg.Options{Quality: q}); err != nil {
		t.Fatal(err)
	}
	return b.Bytes()
}

// withSegment inserts a marker segment right after a JPEG's SOI.
func withSegment(data []byte, marker byte, payload []byte) []byte {
	seg := []byte{0xff, marker, 0, 0}
	binary.BigEndian.PutUint16(seg[2:], uint16(len(payload)+2))
	out := append([]byte{}, data[:2]...)
	out = append(out, seg...)
	out = append(out, payload...)
	return append(out, data[2:]...)
}

// exifWith is an APP1 EXIF payload with an orientation and a marker
// string standing for location and camera data.
func exifWith(orient uint16, secret string) []byte {
	tiff := []byte("MM\x00\x2a\x00\x00\x00\x08")
	tiff = binary.BigEndian.AppendUint16(tiff, 1)
	tiff = binary.BigEndian.AppendUint16(tiff, 0x0112)
	tiff = binary.BigEndian.AppendUint16(tiff, 3)
	tiff = binary.BigEndian.AppendUint32(tiff, 1)
	tiff = binary.BigEndian.AppendUint16(tiff, orient)
	tiff = append(tiff, 0, 0, 0, 0, 0, 0)
	tiff = append(tiff, secret...)
	return append([]byte("Exif\x00\x00"), tiff...)
}

func jpegSize(t *testing.T, data []byte) (int, int) {
	t.Helper()
	cfg, err := jpeg.DecodeConfig(bytes.NewReader(data))
	if err != nil {
		t.Fatalf("not a JPEG: %v", err)
	}
	return cfg.Width, cfg.Height
}

// ---------------------------------------------------------------------------
// Pictures

func TestPhotoForDeviceKeepsWithinTheContract(t *testing.T) {
	// A small JPEG passes, without its metadata.
	small := encodeJPEG(t, testPicture(320, 240, false), 90)
	tagged := withSegment(withSegment(small, 0xe1, exifWith(1, "GPS 52.37N 4.90E")), 0xfe, []byte("camera serial 1234"))
	tagged = withSegment(tagged, 0xe2, append([]byte("ICC_PROFILE\x00\x01\x01"), bytes.Repeat([]byte{1}, 32)...))
	out, err := photoForDevice(tagged)
	if err != nil || contract.ValidateWhatsAppPhoto(out) != nil {
		t.Fatalf("small photo: %v", err)
	}
	if bytes.Contains(out, []byte("GPS")) || bytes.Contains(out, []byte("serial")) || !bytes.Contains(out, []byte("ICC_PROFILE")) {
		t.Fatal("metadata must go, the colour profile stay")
	}
	if w, h := jpegSize(t, out); w != 320 || h != 240 {
		t.Fatalf("small photo resized to %dx%d", w, h)
	}

	// A large one is scaled down, never refused.
	big := encodeJPEG(t, testPicture(5000, 3000, false), 92)
	out, err = photoForDevice(big)
	if err != nil || contract.ValidateWhatsAppPhoto(out) != nil {
		t.Fatalf("large photo: %v", err)
	}
	if w, h := jpegSize(t, out); w > maxPhotoEdge || h > maxPhotoEdge || w*h > maxPhotoPixels || w < 3000 {
		t.Fatalf("large photo scaled to %dx%d", w, h)
	}

	// Too many bytes within the size: encoded again until it fits.
	heavy := encodeJPEG(t, testPicture(1400, 1000, true), 100)
	if len(heavy) <= contract.MaxWhatsAppPhotoBytes {
		t.Fatalf("test picture too small: %d", len(heavy))
	}
	if out, err = photoForDevice(heavy); err != nil || contract.ValidateWhatsAppPhoto(out) != nil {
		t.Fatalf("heavy photo: %v", err)
	}

	// The orientation is applied, and its tag goes.
	turned := withSegment(encodeJPEG(t, testPicture(64, 32, false), 90), 0xe1, exifWith(6, "x"))
	out, err = photoForDevice(turned)
	if err != nil {
		t.Fatal(err)
	}
	if w, h := jpegSize(t, out); w != 32 || h != 64 || jpegOrientation(out) != 1 {
		t.Fatalf("turned photo %dx%d", w, h)
	}

	// PNG (transparent too) becomes a JPEG.
	var pb bytes.Buffer
	trans := image.NewNRGBA(image.Rect(0, 0, 50, 40))
	if err := png.Encode(&pb, trans); err != nil {
		t.Fatal(err)
	}
	if out, err = photoForDevice(pb.Bytes()); err != nil || contract.ValidateWhatsAppPhoto(out) != nil {
		t.Fatalf("png: %v", err)
	}
	if img, err := jpeg.Decode(bytes.NewReader(out)); err != nil {
		t.Fatal(err)
	} else if r, g, b, _ := img.At(10, 10).RGBA(); r>>8 < 240 || g>>8 < 240 || b>>8 < 240 {
		t.Fatal("transparency must show as white")
	}

	// Not a picture, a cut one, or one whose header claims too many
	// pixels (refused before any pixel is allocated).
	bomb := encodeJPEG(t, testPicture(8, 8, false), 90)
	bomb = bytes.Replace(bomb, []byte{0xff, 0xc0, 0x00, 0x11, 0x08, 0x00, 0x08, 0x00, 0x08}, []byte{0xff, 0xc0, 0x00, 0x11, 0x08, 0x7f, 0xff, 0x7f, 0xff}, 1)
	for name, data := range map[string][]byte{
		"empty": nil, "text": []byte("hello"), "cut": big[:len(big)/3], "bomb": bomb,
		"too large": make([]byte, maxPhotoDownloadBytes+1),
	} {
		if _, err := photoForDevice(data); !errors.Is(err, errPhotoUnusable) {
			t.Fatalf("%s: %v", name, err)
		}
	}
}

// insertBeforeEOI puts bytes between the last scan and the end of image.
func insertBeforeEOI(t *testing.T, data, extra []byte) []byte {
	t.Helper()
	if !bytes.HasSuffix(data, []byte{0xff, 0xd9}) {
		t.Fatal("no EOI")
	}
	out := append([]byte{}, data[:len(data)-2]...)
	out = append(out, extra...)
	return append(out, 0xff, 0xd9)
}

func segment(marker byte, payload string) []byte {
	return append([]byte{0xff, marker, byte((len(payload) + 2) >> 8), byte(len(payload) + 2)}, payload...)
}

func TestStripJPEGMetadataEverywhere(t *testing.T) {
	plain := encodeJPEG(t, testPicture(120, 80, false), 85)

	// A plain JPEG (as Go and the cross-service tests encode it) passes
	// byte for byte, through every path.
	if out, err := stripJPEGMetadata(plain); err != nil || !bytes.Equal(out, plain) {
		t.Fatalf("plain JPEG changed: %v", err)
	}
	if out, err := photoForDevice(plain); err != nil || !bytes.Equal(out, plain) {
		t.Fatalf("photoForDevice changed a plain JPEG: %v", err)
	}
	if p, err := prepareOutgoingPhoto(plain); err != nil || !bytes.Equal(p.jpeg, plain) {
		t.Fatalf("prepareOutgoingPhoto changed a plain JPEG: %v", err)
	}

	// Metadata after the scan, and a trailer after the end of image.
	tail := insertBeforeEOI(t, plain, append(segment(0xe1, "Exif\x00\x00GPS after scan"), segment(0xfe, "comment after scan")...))
	tail = append(tail, []byte("MotionPhoto_Data GPS trailer")...)
	out, err := stripJPEGMetadata(tail)
	if err != nil || !bytes.Equal(out, plain) {
		t.Fatalf("metadata after the scan or the trailer stayed: %v", err)
	}
	if out, err := photoForDevice(tail); err != nil || !bytes.Equal(out, plain) || bytes.Contains(out, []byte("GPS")) {
		t.Fatalf("photoForDevice kept metadata: %v", err)
	}
	if p, err := prepareOutgoingPhoto(tail); err != nil || bytes.Contains(p.jpeg, []byte("GPS")) || bytes.Contains(p.jpeg, []byte("MotionPhoto")) {
		t.Fatalf("prepareOutgoingPhoto kept metadata: %v", err)
	}

	// Entropy data with restart markers and stuffed bytes is copied whole.
	rst := []byte{0x12, 0xff, 0x00, 0x34, 0xff, 0xd0, 0x56, 0xff, 0xff, 0xd9}
	synthetic := append([]byte{0xff, 0xd8}, segment(0xe1, "Exif\x00\x00x")...)
	synthetic = append(synthetic, segment(0xda, "scan")...)
	synthetic = append(synthetic, rst...)
	want := append([]byte{0xff, 0xd8}, segment(0xda, "scan")...)
	want = append(want, rst[:len(rst)-2]...)
	want = append(want, 0xff, 0xd9)
	if out, err := stripJPEGMetadata(synthetic); err != nil || !bytes.Equal(out, want) {
		t.Fatalf("scan data: %x %v", out, err)
	}

	// Unusual files are refused, so the caller encodes them again.
	for name, data := range map[string][]byte{
		"no EOI":          plain[:len(plain)-2],
		"no scan":         append(append([]byte{0xff, 0xd8}, segment(0xdb, "q")...), 0xff, 0xd9),
		"reserved":        insertBeforeEOI(t, plain, segment(0xf7, "jpeg-ls")),
		"stray marker":    insertBeforeEOI(t, plain, []byte{0xff, 0x01}),
		"cut segment":     append([]byte{0xff, 0xd8}, 0xff, 0xe1, 0x00, 0x40, 'x'),
		"nested SOI":      insertBeforeEOI(t, plain, []byte{0xff, 0xd8}),
		"not a JPEG":      []byte("GIF89a"),
		"bad length":      append([]byte{0xff, 0xd8}, 0xff, 0xe1, 0x00, 0x01),
		"garbage between": insertBeforeEOI(t, plain, []byte{0x00, 0x00}),
	} {
		if _, err := stripJPEGMetadata(data); err == nil && name != "garbage between" {
			t.Fatalf("%s: accepted", name)
		}
	}
	// An unusual file never passes as it is: it is encoded again when Go
	// can read it, else refused.
	for name, data := range map[string][]byte{
		"reserved marker": insertBeforeEOI(t, plain, append(segment(0xf7, "GPS odd"), segment(0xfe, "GPS")...)),
		"no EOI":          append(append([]byte{}, plain[:len(plain)-2]...), segment(0xfe, "GPS")...),
	} {
		out, err := photoForDevice(data)
		if err == nil && (bytes.Equal(out, data) || bytes.Contains(out, []byte("GPS")) || contract.ValidateWhatsAppPhoto(out) != nil) {
			t.Fatalf("%s passed as it was", name)
		}
		if err != nil && !errors.Is(err, errPhotoUnusable) {
			t.Fatalf("%s: %v", name, err)
		}
	}
}

func TestPrepareOutgoingPhoto(t *testing.T) {
	src := withSegment(encodeJPEG(t, testPicture(80, 40, false), 90), 0xe1, exifWith(6, "GPS home"))
	p, err := prepareOutgoingPhoto(src)
	if err != nil {
		t.Fatal(err)
	}
	if p.width != 40 || p.height != 80 || bytes.Contains(p.jpeg, []byte("GPS")) || contract.ValidateWhatsAppPhoto(p.jpeg) != nil {
		t.Fatalf("prepared %dx%d", p.width, p.height)
	}
	if tw, th := jpegSize(t, p.thumbnail); tw > photoThumbEdge || th > photoThumbEdge || th <= tw {
		t.Fatalf("thumbnail %dx%d", tw, th)
	}
	if _, err := prepareOutgoingPhoto(src[:len(src)-200]); err == nil {
		t.Fatal("a cut JPEG passed")
	}
}

func TestMemFileIsBounded(t *testing.T) {
	f := &memFile{limit: 10}
	if n, err := f.Write([]byte("0123456789")); n != 10 || err != nil {
		t.Fatal(n, err)
	}
	if _, err := f.Write([]byte("x")); !errors.Is(err, errPhotoTooLarge) {
		t.Fatalf("grew past its limit: %v", err)
	}
	if _, err := f.Seek(2, io.SeekStart); err != nil {
		t.Fatal(err)
	}
	b := make([]byte, 3)
	if n, err := f.Read(b); n != 3 || err != nil || string(b) != "234" {
		t.Fatal(n, err, string(b))
	}
	if err := f.Truncate(4); err != nil || len(f.data) != 4 {
		t.Fatal(err)
	}
	if st, _ := f.Stat(); st.Size() != 4 {
		t.Fatal("stat size")
	}
	if n, err := f.ReadAt(b, 3); n != 1 || err != io.EOF {
		t.Fatal(n, err)
	}
	if err := f.Truncate(11); !errors.Is(err, errPhotoTooLarge) {
		t.Fatal("truncate grew past the limit")
	}
}

// Whatsmeow decrypts a download in place in its file: the same calls on a
// memFile give the plaintext back.
func TestMemFileDecryptsInPlace(t *testing.T) {
	key, iv := bytes.Repeat([]byte{3}, 32), bytes.Repeat([]byte{5}, 16)
	plain := encodeJPEG(t, testPicture(70, 50, false), 80)
	enc, err := cbcutil.Encrypt(key, iv, plain)
	if err != nil {
		t.Fatal(err)
	}
	f := &memFile{limit: int64(len(enc))}
	if _, err := f.Write(enc); err != nil {
		t.Fatal(err)
	}
	if _, err := f.Seek(0, io.SeekStart); err != nil {
		t.Fatal(err)
	}
	if err := cbcutil.DecryptFile(key, iv, f); err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(f.data, plain) {
		t.Fatal("decrypted bytes differ")
	}
}

func TestPhotoRefOnlyForOrdinaryPhotos(t *testing.T) {
	media := newFakePhotoMedia()
	img := media.host("a", []byte("x"), "image/jpeg")
	if r := photoRefFrom(img); r == nil || r.Mimetype != "image/jpeg" {
		t.Fatal("a complete reference was dropped")
	}
	for name, change := range map[string]func(*waE2E.ImageMessage){
		"view once": func(m *waE2E.ImageMessage) { m.ViewOnce = proto.Bool(true) },
		"short key": func(m *waE2E.ImageMessage) { m.MediaKey = m.MediaKey[:16] },
		"no path":   func(m *waE2E.ImageMessage) { m.DirectPath = nil },
		"bad path":  func(m *waE2E.ImageMessage) { m.DirectPath = proto.String("/a b") },
		"webp":      func(m *waE2E.ImageMessage) { m.Mimetype = proto.String("image/webp") },
		"too large": func(m *waE2E.ImageMessage) { m.FileLength = proto.Uint64(maxPhotoDownloadBytes + 1) },
	} {
		m := proto.Clone(img).(*waE2E.ImageMessage)
		change(m)
		if photoRefFrom(m) != nil {
			t.Fatalf("%s: kept a reference", name)
		}
	}
	// Through the extractor, a view-once photo never keeps one.
	flagged := proto.Clone(img).(*waE2E.ImageMessage)
	flagged.ViewOnce = proto.Bool(true)
	c, _, ok := extractContentFromMessage(context.Background(), nil, types.EmptyJID, types.EmptyJID, &waE2E.Message{ImageMessage: flagged}, false, false)
	if !ok || c.Kind != ProtocolContentViewOnce || c.Photo != nil {
		t.Fatalf("view once content: %+v", c)
	}
	c, _, ok = extractContentFromMessage(context.Background(), nil, types.EmptyJID, types.EmptyJID, &waE2E.Message{ImageMessage: img}, false, true)
	if !ok || c.Photo != nil {
		t.Fatal("a spoiler photo kept its reference")
	}
}

// ---------------------------------------------------------------------------
// Incoming photos over the bridge

func (h *harness) photo(id contract.WhatsAppMessageID) []byte {
	h.t.Helper()
	var p contract.WhatsAppPhoto
	h.ok(contract.BridgeOpPhoto, contract.WhatsAppBridgeMessage{MessageID: id}, &p)
	if contract.ValidateWhatsAppPhoto(p.JPEG) != nil {
		h.t.Fatal("photo outside the contract")
	}
	return p.JPEG
}

func messageByText(t *testing.T, ms []contract.WhatsAppMessage, text string) contract.WhatsAppMessage {
	t.Helper()
	for _, m := range ms {
		if m.Text == text {
			return m
		}
	}
	t.Fatalf("no message %q", text)
	return contract.WhatsAppMessage{}
}

func (ib *inbox) photoRowsForTest(t *testing.T) (rows, cached int) {
	t.Helper()
	ib.mu.Lock()
	defer ib.mu.Unlock()
	if err := ib.db.QueryRow(`SELECT count(*), count(jpeg) FROM link_wa_photo`).Scan(&rows, &cached); err != nil {
		t.Fatal(err)
	}
	return rows, cached
}

func TestBridgePhotoDownloadCacheAndPrivacy(t *testing.T) {
	h, media := photoHarness(t, harnessOpts{})
	cli := h.cli()
	now := time.Now()
	big := withSegment(encodeJPEG(t, testPicture(4800, 3200, false), 90), 0xe1, exifWith(1, "GPS 52.37N"))
	small := encodeJPEG(t, testPicture(200, 100, false), 85)
	cli.emit(photoEvent("IMG-BIG", directFrom(testPeerPN), now.Add(-3*time.Second), media.host("big", big, "image/jpeg"), "Harbour"))
	cli.emit(photoEvent("IMG-SMALL", directFrom(testPeerPN), now.Add(-2*time.Second), media.host("small", small, "image/jpeg; codecs=x"), "Boat"))
	vo := photoEvent("IMG-VO", directFrom(testPeerPN), now.Add(-time.Second), media.host("vo", small, "image/jpeg"), "secret")
	vo.Message = &waE2E.Message{ViewOnceMessageV2: &waE2E.FutureProofMessage{Message: vo.Message}}
	cli.emit(vo)

	chat := chatByPhone(t, h.chats(), testPeerE164)
	msgs := h.messages(chat.ChatID)
	bigMsg, smallMsg := messageByText(t, msgs, "Harbour"), messageByText(t, msgs, "Boat")
	if !bigMsg.PhotoAvailable || !smallMsg.PhotoAvailable || bigMsg.Kind != contract.WhatsAppKindPhoto {
		t.Fatalf("photos not available: %+v", msgs)
	}
	var voMsg contract.WhatsAppMessage
	for _, m := range msgs {
		if m.Kind != contract.WhatsAppKindPhoto {
			voMsg = m
		}
	}
	if voMsg.MessageID == "" || voMsg.PhotoAvailable || voMsg.Text != "" {
		t.Fatalf("view once: %+v", voMsg)
	}
	if rows, _ := h.svc.inbox.photoRowsForTest(t); rows != 2 {
		t.Fatalf("photo rows = %d, want 2 (never one for view once)", rows)
	}

	got := h.photo(bigMsg.MessageID)
	if w, hh := jpegSize(t, got); w > maxPhotoEdge || hh > maxPhotoEdge || w*hh > maxPhotoPixels {
		t.Fatalf("big photo %dx%d", w, hh)
	}
	if bytes.Contains(got, []byte("GPS")) {
		t.Fatal("metadata reached the phone")
	}
	if again := h.photo(bigMsg.MessageID); !bytes.Equal(again, got) {
		t.Fatal("the cache answered another photo")
	}
	if d, _, _ := media.counts(); d != 1 {
		t.Fatalf("downloads = %d, want 1 (then the cache)", d)
	}
	h.photo(smallMsg.MessageID)
	h.fails(contract.BridgeOpPhoto, contract.WhatsAppBridgeMessage{MessageID: voMsg.MessageID}, contract.ErrNotFound)
	h.fails(contract.BridgeOpPhoto, contract.WhatsAppBridgeMessage{MessageID: messageByText(t, h.messages(chat.ChatID), "Boat").MessageID[:3] + "x"}, contract.ErrInvalidField)
	if d, _, _ := media.counts(); d != 2 {
		t.Fatalf("downloads = %d, want 2", d)
	}

	// Deleted for everyone: the photo and its cache go at once.
	cli.emit(revokeEvent("REV-1", directFrom(testPeerPN), testPeerPN, "IMG-SMALL", false))
	waitFor(t, "revoke", func() bool { return h.message(smallMsg.MessageID).Revoked })
	if m := h.message(smallMsg.MessageID); m.PhotoAvailable || m.Validate() != nil {
		t.Fatalf("revoked photo: %+v", m)
	}
	h.fails(contract.BridgeOpPhoto, contract.WhatsAppBridgeMessage{MessageID: smallMsg.MessageID}, contract.ErrNotFound)
	if rows, cached := h.svc.inbox.photoRowsForTest(t); rows != 1 || cached != 1 {
		t.Fatalf("after revoke: rows %d cached %d", rows, cached)
	}

	// An unlink purges every photo.
	h.ok(contract.BridgeOpUnlink, contract.WhatsAppUnlinkRequest{Confirm: contract.WhatsAppUnlinkConfirmation}, nil)
	h.fails(contract.BridgeOpPhoto, contract.WhatsAppBridgeMessage{MessageID: bigMsg.MessageID}, contract.ErrWhatsAppNotLinked)
	if rows, _ := h.svc.inbox.photoRowsForTest(t); rows != 0 {
		t.Fatalf("photos left after unlink: %d", rows)
	}
}

func TestBridgePhotoGoneOfflineAndPaused(t *testing.T) {
	h, media := photoHarness(t, harnessOpts{})
	cli := h.cli()
	pic := encodeJPEG(t, testPicture(120, 90, false), 85)
	gone := media.host("gone", pic, "image/jpeg")
	flaky := media.host("flaky", pic, "image/jpeg")
	media.mu.Lock()
	delete(media.blobs, gone.GetDirectPath())
	media.errs[flaky.GetDirectPath()] = errors.New("network down")
	media.mu.Unlock()
	cli.emit(photoEvent("IMG-GONE", directFrom(testPeerPN), time.Now().Add(-2*time.Second), gone, "Gone"))
	cli.emit(photoEvent("IMG-FLAKY", directFrom(testPeerPN), time.Now().Add(-time.Second), flaky, "Flaky"))
	chat := chatByPhone(t, h.chats(), testPeerE164)
	goneMsg := messageByText(t, h.messages(chat.ChatID), "Gone")
	flakyMsg := messageByText(t, h.messages(chat.ChatID), "Flaky")
	cur := h.changes("").Cursor

	// WhatsApp no longer has it: a placeholder from now on, and the
	// phones hear of it.
	h.fails(contract.BridgeOpPhoto, contract.WhatsAppBridgeMessage{MessageID: goneMsg.MessageID}, contract.ErrNotFound)
	after := h.message(goneMsg.MessageID)
	if after.PhotoAvailable || after.Version <= goneMsg.Version {
		t.Fatalf("gone photo: %+v", after)
	}
	found := false
	for _, m := range h.changes(cur).Messages {
		found = found || (m.MessageID == goneMsg.MessageID && !m.PhotoAvailable)
	}
	if !found {
		t.Fatal("the change was not in the feed")
	}

	// A failure that may pass leaves it available.
	h.fails(contract.BridgeOpPhoto, contract.WhatsAppBridgeMessage{MessageID: flakyMsg.MessageID}, contract.ErrWhatsAppUnavailable)
	if !h.message(flakyMsg.MessageID).PhotoAvailable {
		t.Fatal("a passing failure removed the photo")
	}
	media.mu.Lock()
	delete(media.errs, flaky.GetDirectPath())
	media.mu.Unlock()

	// Paused: nothing is downloaded.
	on, off := true, false
	h.ok(contract.BridgeOpSettings, contract.WhatsAppSettingsPatch{Paused: &on}, nil)
	before, _, _ := media.counts()
	h.fails(contract.BridgeOpPhoto, contract.WhatsAppBridgeMessage{MessageID: flakyMsg.MessageID}, contract.ErrWhatsAppPaused)
	if d, _, _ := media.counts(); d != before {
		t.Fatal("downloaded while paused")
	}
	h.ok(contract.BridgeOpSettings, contract.WhatsAppSettingsPatch{Paused: &off}, nil)
	waitFor(t, "connected", func() bool { return h.status().State == contract.WhatsAppConnected })
	h.photo(flakyMsg.MessageID)
}

func TestBridgePhotoConcurrentRequestsShareOneDownload(t *testing.T) {
	h, media := photoHarness(t, harnessOpts{})
	release := make(chan struct{})
	media.onDownload = func() { <-release }
	h.cli().emit(photoEvent("IMG-1", directFrom(testPeerPN), time.Now(), media.host("one", encodeJPEG(t, testPicture(60, 60, false), 80), "image/jpeg"), "One"))
	chat := chatByPhone(t, h.chats(), testPeerE164)
	id := messageByText(t, h.messages(chat.ChatID), "One").MessageID
	var wg sync.WaitGroup
	for range 3 {
		wg.Go(func() {
			var p contract.WhatsAppPhoto
			h.ok(contract.BridgeOpPhoto, contract.WhatsAppBridgeMessage{MessageID: id}, &p)
		})
	}
	waitFor(t, "one download", func() bool { d, _, _ := media.counts(); return d == 1 })
	time.Sleep(50 * time.Millisecond)
	close(release)
	wg.Wait()
	if d, _, _ := media.counts(); d != 1 {
		t.Fatalf("downloads = %d", d)
	}
}

func TestBridgePhotoCacheIsBounded(t *testing.T) {
	oldMax, oldTTL := photoCacheMaxBytes, photoCacheTTL
	t.Cleanup(func() { photoCacheMaxBytes, photoCacheTTL = oldMax, oldTTL })
	clk := ephemeralClock()
	h, media := photoHarness(t, harnessOpts{now: clk.Now})
	cli := h.cli()
	a := encodeJPEG(t, testPicture(300, 200, false), 90)
	b := encodeJPEG(t, testPicture(200, 300, false), 90)
	photoCacheMaxBytes = int64(max(len(a), len(b)) + 10)
	cli.emit(photoEvent("IMG-A", directFrom(testPeerPN), clk.Now().Add(-2*time.Second), media.host("a", a, "image/jpeg"), "A"))
	cli.emit(photoEvent("IMG-B", directFrom(testPeerPN), clk.Now().Add(-time.Second), media.host("b", b, "image/jpeg"), "B"))
	chat := chatByPhone(t, h.chats(), testPeerE164)
	idA, idB := messageByText(t, h.messages(chat.ChatID), "A").MessageID, messageByText(t, h.messages(chat.ChatID), "B").MessageID
	h.photo(idA)
	clk.Advance(time.Second)
	h.photo(idB) // pushes A out
	if rows, cached := h.svc.inbox.photoRowsForTest(t); rows != 2 || cached != 1 {
		t.Fatalf("rows %d cached %d", rows, cached)
	}
	if !h.message(idA).PhotoAvailable {
		t.Fatal("an evicted photo must stay available")
	}
	h.photo(idA)
	if d, _, _ := media.counts(); d != 3 {
		t.Fatalf("downloads = %d, want 3", d)
	}
	// Unused past the TTL: the sweep lets it go.
	clk.Advance(photoCacheTTL + time.Minute)
	if err := h.svc.inbox.sweep(context.Background()); err != nil {
		t.Fatal(err)
	}
	if _, cached := h.svc.inbox.photoRowsForTest(t); cached != 0 {
		t.Fatalf("cached after the TTL: %d", cached)
	}
	// Past the message retention the messages go, and their photos with
	// them.
	clk.Advance(contract.WhatsAppRetention)
	if err := h.svc.inbox.sweep(context.Background()); err != nil {
		t.Fatal(err)
	}
	if rows, _ := h.svc.inbox.photoRowsForTest(t); rows != 0 {
		t.Fatalf("photos outlived their messages: %d", rows)
	}
}

func TestBridgeDisappearingPhotoLeavesWithItsMessage(t *testing.T) {
	clk := ephemeralClock()
	h, media := photoHarness(t, harnessOpts{now: clk.Now})
	img := media.host("eph", encodeJPEG(t, testPicture(50, 50, false), 80), "image/jpeg")
	img.ContextInfo = &waE2E.ContextInfo{Expiration: proto.Uint32(3600)}
	h.cli().emit(photoEvent("IMG-EPH", directFrom(testPeerPN), clk.Now(), img, "Soon gone"))
	chat := chatByPhone(t, h.chats(), testPeerE164)
	m := messageByText(t, h.messages(chat.ChatID), "Soon gone")
	h.photo(m.MessageID)
	clk.Advance(time.Hour + time.Second)
	h.fails(contract.BridgeOpPhoto, contract.WhatsAppBridgeMessage{MessageID: m.MessageID}, contract.ErrNotFound)
	if rows, _ := h.svc.inbox.photoRowsForTest(t); rows != 0 {
		t.Fatalf("an expired photo stayed: %d", rows)
	}
}

func TestBridgePhotoFromHistory(t *testing.T) {
	h, media := photoHarness(t, harnessOpts{})
	c := h.cli()
	now := time.Now().Truncate(time.Second)
	c.emit(textEvent("live", directFrom(testPeerPN), now, "Newest"))
	pic := encodeJPEG(t, testPicture(90, 60, false), 85)
	img := photoEvent("old-photo", directFrom(testPeerPN), now, media.host("hist", pic, "image/jpeg"), "From the archive").Message
	vo := photoEvent("old-vo", directFrom(testPeerPN), now, media.host("hist-vo", pic, "image/jpeg"), "").Message
	vo = &waE2E.Message{ViewOnceMessageV2: &waE2E.FutureProofMessage{Message: vo}}
	msg := func(id string, m *waE2E.Message, at time.Time) *waHistorySync.HistorySyncMsg {
		return &waHistorySync.HistorySyncMsg{Message: &waWeb.WebMessageInfo{
			Key: &waCommon.MessageKey{ID: proto.String(id), FromMe: proto.Bool(false)}, MessageTimestamp: proto.Uint64(uint64(at.Unix())), Message: m,
		}}
	}
	batch := historyBatch(testPeerPN, msg("old-photo", img, now.Add(-time.Hour)), msg("old-vo", vo, now.Add(-30*time.Minute)))
	h.svc.importHistory(historyJob{source: c, gen: h.svc.inbox.generation(), data: batch})
	chat := chatByPhone(t, h.chats(), testPeerE164)
	msgs := h.messages(chat.ChatID)
	old := messageByText(t, msgs, "From the archive")
	if !old.PhotoAvailable {
		t.Fatalf("history photo: %+v", msgs)
	}
	for _, m := range msgs {
		if m.Kind != contract.WhatsAppKindPhoto && m.Kind != contract.WhatsAppKindText && m.PhotoAvailable {
			t.Fatal("history view once is available")
		}
	}
	if got := h.photo(old.MessageID); !bytes.Equal(got, pic) {
		t.Fatal("history photo differs")
	}
}

// ---------------------------------------------------------------------------
// Sending photos

func (h *harness) sendPhoto(dev contract.DeviceID, key string, req contract.SendWhatsAppRequest) contract.WhatsAppBridgeSent {
	h.t.Helper()
	var out contract.WhatsAppBridgeSent
	h.ok(contract.BridgeOpSendPhoto, bridgeSendOf(dev, key, req), &out)
	if fe := out.Message.Validate(); fe != nil {
		h.t.Fatalf("sent photo invalid: %+v", fe)
	}
	return out
}

func TestBridgeSendPhotoOnceWithCaption(t *testing.T) {
	h, media := photoHarness(t, harnessOpts{})
	chat := newChat(t, h, testPeerPN, testPeerE164)
	pic := withSegment(encodeJPEG(t, testPicture(160, 80, false), 85), 0xe1, exifWith(6, "GPS home"))

	sent := h.sendPhoto(devA, testKey(1), contract.SendWhatsAppRequest{ChatID: chat.ChatID, Text: "Look", JPEG: pic})
	m := sent.Message
	if m.Kind != contract.WhatsAppKindPhoto || m.Text != "Look" || !m.PhotoAvailable || m.Origin != contract.WhatsAppFromLink || sent.Replayed {
		t.Fatalf("sent = %+v", sent)
	}
	_, ups, sends := media.counts()
	if ups != 1 || sends != 1 || h.cli().sends() != 0 {
		t.Fatalf("uploads %d photo sends %d text sends %d", ups, sends, h.cli().sends())
	}
	media.mu.Lock()
	up, ps := media.uploads[0], media.sends[0]
	media.mu.Unlock()
	if bytes.Contains(up, []byte("GPS")) || ps.p.caption != "Look" || ps.p.width != 80 || ps.p.height != 160 || len(ps.p.thumbnail) == 0 {
		t.Fatalf("photo as sent: %dx%d %q", ps.p.width, ps.p.height, ps.p.caption)
	}
	if w, hh := jpegSize(t, up); w != 80 || hh != 160 {
		t.Fatalf("uploaded %dx%d", w, hh)
	}
	// The phone can show what it sent, from the cache.
	if got := h.photo(m.MessageID); !bytes.Equal(got, up) {
		t.Fatal("the sent photo differs")
	}
	if d, _, _ := media.counts(); d != 0 {
		t.Fatal("downloaded a photo Link holds")
	}

	// The same request with the key: the saved answer, nothing again.
	again := h.sendPhoto(devA, testKey(1), contract.SendWhatsAppRequest{ChatID: chat.ChatID, Text: "Look", JPEG: pic})
	if !again.Replayed || again.Message.MessageID != m.MessageID {
		t.Fatalf("replay = %+v", again)
	}
	other := encodeJPEG(t, testPicture(50, 50, false), 80)
	h.fails(contract.BridgeOpSendPhoto, bridgeSendOf(devA, testKey(1), contract.SendWhatsAppRequest{ChatID: chat.ChatID, Text: "Look", JPEG: other}), contract.ErrIdempotencyKeyReused)
	h.fails(contract.BridgeOpSend, bridgeSendOf(devA, testKey(1), contract.SendWhatsAppRequest{ChatID: chat.ChatID, Text: "Look"}), contract.ErrIdempotencyKeyReused)
	var lookup contract.WhatsAppMessageResponse
	h.ok(contract.BridgeOpSendLookup, contract.WhatsAppBridgeSendKey{DeviceID: devA, IdempotencyKey: testKey(1)}, &lookup)
	if lookup.Message.MessageID != m.MessageID || !lookup.Message.PhotoAvailable {
		t.Fatal("send_lookup lost the photo")
	}
	if _, ups, sends := media.counts(); ups != 1 || sends != 1 {
		t.Fatalf("sent again: uploads %d sends %d", ups, sends)
	}

	// No caption is fine.
	bare := h.sendPhoto(devA, testKey(2), contract.SendWhatsAppRequest{ChatID: chat.ChatID, JPEG: other})
	if bare.Message.Text != "" || bare.Message.Kind != contract.WhatsAppKindPhoto {
		t.Fatalf("bare = %+v", bare.Message)
	}
}

func TestBridgeSendPhotoRefusesDowngradesAndBadPhotos(t *testing.T) {
	h, media := photoHarness(t, harnessOpts{})
	chat := newChat(t, h, testPeerPN, testPeerE164)
	pic := encodeJPEG(t, testPicture(40, 30, false), 80)
	for name, tc := range map[string]struct {
		op    contract.WhatsAppBridgeOp
		req   contract.SendWhatsAppRequest
		field string
	}{
		"photo by the text op": {contract.BridgeOpSend, contract.SendWhatsAppRequest{ChatID: chat.ChatID, Text: "Hi", JPEG: pic}, "jpeg"},
		"text by the photo op": {contract.BridgeOpSendPhoto, contract.SendWhatsAppRequest{ChatID: chat.ChatID, Text: "Hi"}, "jpeg"},
		"photo to a number":    {contract.BridgeOpSendPhoto, contract.SendWhatsAppRequest{To: testPeerE164, JPEG: pic}, "to"},
		"photo without a chat": {contract.BridgeOpSendPhoto, contract.SendWhatsAppRequest{JPEG: pic}, "chat_id"},
		"not a jpeg":           {contract.BridgeOpSendPhoto, contract.SendWhatsAppRequest{ChatID: chat.ChatID, JPEG: []byte("not a picture")}, "jpeg"},
		"cut jpeg":             {contract.BridgeOpSendPhoto, contract.SendWhatsAppRequest{ChatID: chat.ChatID, JPEG: pic[:len(pic)/2]}, "jpeg"},
		"bad caption":          {contract.BridgeOpSendPhoto, contract.SendWhatsAppRequest{ChatID: chat.ChatID, Text: "a\x00b", JPEG: pic}, "text"},
	} {
		e := h.fails(tc.op, bridgeSendOf(devA, testKey(9), tc.req), contract.ErrInvalidField)
		if e.Field != tc.field {
			t.Fatalf("%s: field %q, want %q", name, e.Field, tc.field)
		}
	}
	// An empty "jpeg" on the text op is still a photo field: refused.
	raw := []byte(`{"device_id":"` + string(devA) + `","device_name":"Test phone","idempotency_key":"` + testKey(8) +
		`","chat_id":"` + string(chat.ChatID) + `","text":"Hi","jpeg":""}`)
	if st, _, out := h.raw(http.MethodPost, contract.BridgeOpSend.Path(), "application/json", raw); st != http.StatusUnprocessableEntity || !bytes.Contains(out, []byte(`"field":"jpeg"`)) {
		t.Fatalf("empty jpeg on the text op: %d %s", st, out)
	}
	if _, ups, sends := media.counts(); ups != 0 || sends != 0 || h.cli().sends() != 0 {
		t.Fatal("a refused request reached WhatsApp")
	}

	// Body limits: a photo may be larger than a text, within its own cap.
	big, _ := jsonBody(t, bridgeSendOf(devA, testKey(3), contract.SendWhatsAppRequest{ChatID: chat.ChatID, JPEG: bytes.Repeat([]byte{1}, 20<<10)}))
	if st, _, _ := h.raw(http.MethodPost, contract.BridgeOpSend.Path(), "application/json", big); st != http.StatusRequestEntityTooLarge {
		t.Fatalf("text op took %d bytes: %d", len(big), st)
	}
	if st, _, out := h.raw(http.MethodPost, contract.BridgeOpSendPhoto.Path(), "application/json", big); st != http.StatusUnprocessableEntity {
		t.Fatalf("photo op: %d %s", st, out) // read, then refused as no JPEG
	}
	huge := bytes.Repeat([]byte(" "), contract.WhatsAppBridgeMaxPhotoRequestBytes+1)
	if st, _, _ := h.raw(http.MethodPost, contract.BridgeOpSendPhoto.Path(), "application/json", huge); st != http.StatusRequestEntityTooLarge {
		t.Fatalf("photo op past its cap: %d", st)
	}

	// A failed upload reserves nothing: the key may be used again.
	media.mu.Lock()
	media.uploadErr = errors.New("upload failed")
	media.mu.Unlock()
	h.fails(contract.BridgeOpSendPhoto, bridgeSendOf(devA, testKey(4), contract.SendWhatsAppRequest{ChatID: chat.ChatID, JPEG: pic}), contract.ErrWhatsAppUnavailable)
	media.mu.Lock()
	media.uploadErr = nil
	media.mu.Unlock()
	if s := h.sendPhoto(devA, testKey(4), contract.SendWhatsAppRequest{ChatID: chat.ChatID, JPEG: pic}); s.Replayed {
		t.Fatal("a failed upload left a send record")
	}
}

func TestBridgeSendPhotoToAGroup(t *testing.T) {
	h, media := photoHarness(t, harnessOpts{setup: func(f *linkFake) {
		f.addLIDMapping(testPeerLID, testPeerPN)
		f.groups[testGroupJID] = &types.GroupInfo{
			JID:       testGroupJID,
			GroupName: types.GroupName{Name: "Sailing"},
			Participants: []types.GroupParticipant{
				{JID: testOwnLID, LID: testOwnLID, PhoneNumber: testOwnPN},
				{JID: testPeerLID, LID: testPeerLID, PhoneNumber: testPeerPN},
			},
		}
	}})
	h.cli().emit(textEvent("G-1", groupFrom(testGroupJID, testPeerLID, testPeerPN), time.Now(), "Pictures?"))
	var group contract.WhatsAppChat
	waitFor(t, "group", func() bool {
		for _, c := range h.chats() {
			if c.Kind == contract.WhatsAppChatGroup && c.Name == "Sailing" && c.CanSend {
				group = c
				return true
			}
		}
		return false
	})
	sent := h.sendPhoto(devA, testKey(1), contract.SendWhatsAppRequest{ChatID: group.ChatID, Text: "Here", JPEG: encodeJPEG(t, testPicture(40, 40, false), 80)})
	waitFor(t, "sent", func() bool { return h.message(sent.Message.MessageID).Status != contract.WhatsAppSending })
	media.mu.Lock()
	defer media.mu.Unlock()
	if len(media.sends) != 1 || media.sends[0].to != testGroupJID || media.sends[0].p.caption != "Here" {
		t.Fatalf("group photo sends: %+v", media.sends)
	}
}

func jsonBody(t *testing.T, v any) ([]byte, error) {
	t.Helper()
	b, err := json.Marshal(v)
	if err != nil {
		t.Fatal(err)
	}
	return b, nil
}
