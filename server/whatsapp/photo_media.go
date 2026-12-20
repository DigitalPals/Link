package main

import (
	"context"
	"errors"
	"io"
	"io/fs"
	"os"
	"strings"
	"time"

	"go.mau.fi/whatsmeow"
	"go.mau.fi/whatsmeow/proto/waE2E"
	"go.mau.fi/whatsmeow/types"
	"google.golang.org/protobuf/proto"
)

// Photos over WhatsApp: downloading one on demand, uploading one a phone
// sends and sending its message. WhatsApp's media is encrypted end to end;
// Whatsmeow checks the ciphertext hash, the MAC and the plaintext hash of
// every download. The plaintext stays in memory, bounded, and is never
// written to disk outside the encrypted store.

// waPhotoClient is implemented by *realWAClient. Like waMessenger it is
// optional, so minimal test fakes need not implement it.
type waPhotoClient interface {
	DownloadPhoto(ctx context.Context, ref ProtocolPhotoRef) ([]byte, error)
	UploadPhoto(ctx context.Context, jpeg []byte) (whatsmeow.UploadResponse, error)
	SendPhotoMessage(ctx context.Context, to types.JID, id types.MessageID, p outgoingPhoto, timer disappearing) (whatsmeow.SendResponse, error)
}

var _ waPhotoClient = (*realWAClient)(nil)

// outgoingPhoto is an uploaded photo and what its message says of it.
type outgoingPhoto struct {
	upload        whatsmeow.UploadResponse
	caption       string
	width, height int
	thumbnail     []byte
}

// photoMimeTypes are the photo types Link downloads and shows.
var photoMimeTypes = map[string]bool{"image/jpeg": true, "image/png": true}

// photoRefFrom keeps an ordinary photo's download reference when it is
// complete and plausible, else nil (the message stays a placeholder).
func photoRefFrom(img *waE2E.ImageMessage) *ProtocolPhotoRef {
	if img == nil || img.GetViewOnce() {
		return nil
	}
	mime := strings.ToLower(strings.TrimSpace(strings.SplitN(img.GetMimetype(), ";", 2)[0]))
	ref := &ProtocolPhotoRef{
		DirectPath:    img.GetDirectPath(),
		MediaKey:      append([]byte(nil), img.GetMediaKey()...),
		FileSHA256:    append([]byte(nil), img.GetFileSHA256()...),
		FileEncSHA256: append([]byte(nil), img.GetFileEncSHA256()...),
		FileLength:    img.GetFileLength(),
		Mimetype:      mime,
	}
	if !ref.valid() {
		return nil
	}
	return ref
}

func (r *ProtocolPhotoRef) valid() bool {
	if r == nil || !photoMimeTypes[r.Mimetype] || len(r.MediaKey) != 32 || len(r.FileSHA256) != 32 || len(r.FileEncSHA256) != 32 ||
		r.FileLength == 0 || r.FileLength > maxPhotoDownloadBytes {
		return false
	}
	p := r.DirectPath
	if len(p) < 2 || len(p) > 2048 || p[0] != '/' {
		return false
	}
	for i := 0; i < len(p); i++ {
		if p[i] <= 0x20 || p[i] >= 0x7f {
			return false
		}
	}
	return true
}

// ---------------------------------------------------------------------------
// The real client

func (c *realWAClient) DownloadPhoto(ctx context.Context, ref ProtocolPhotoRef) ([]byte, error) {
	if c.cli == nil {
		return nil, whatsmeow.ErrClientIsNil
	}
	if !ref.valid() {
		return nil, errPhotoUnusable
	}
	// Ciphertext: the plaintext padded to the AES block, and a 10 byte MAC.
	limit := int64(ref.FileLength) + 16 + 10
	var err error
	for range 2 {
		// Whatsmeow tries the next media host on the same file without
		// rewinding it, which can only fail its MAC check: one more
		// attempt starts afresh.
		f := &memFile{limit: limit}
		err = c.cli.DownloadMediaWithPathToFile(ctx, ref.DirectPath, ref.FileEncSHA256, ref.FileSHA256, ref.MediaKey,
			whatsmeow.MediaImage, "", false, f)
		if err == nil {
			return f.data, nil
		}
		if !errors.Is(err, whatsmeow.ErrInvalidMediaHMAC) || ctx.Err() != nil {
			break
		}
	}
	return nil, err
}

func (c *realWAClient) UploadPhoto(ctx context.Context, jpeg []byte) (whatsmeow.UploadResponse, error) {
	if c.cli == nil {
		return whatsmeow.UploadResponse{}, whatsmeow.ErrClientIsNil
	}
	return c.cli.Upload(ctx, jpeg, whatsmeow.MediaImage)
}

func (c *realWAClient) SendPhotoMessage(ctx context.Context, to types.JID, id types.MessageID, p outgoingPhoto, timer disappearing) (whatsmeow.SendResponse, error) {
	if c.cli == nil {
		return whatsmeow.SendResponse{}, whatsmeow.ErrClientIsNil
	}
	return c.cli.SendMessage(ctx, to, photoMessage(p, timer), whatsmeow.SendRequestExtra{
		ID:               id,
		Timeout:          defaultSendTimeout,
		CheckPermissions: to.Server == types.GroupServer,
	})
}

// photoMessage is a photo as WhatsApp's apps send it: the upload, its
// size, a small preview, an optional caption and the chat's timer.
func photoMessage(p outgoingPhoto, timer disappearing) *waE2E.Message {
	img := &waE2E.ImageMessage{
		URL:           proto.String(p.upload.URL),
		DirectPath:    proto.String(p.upload.DirectPath),
		MediaKey:      p.upload.MediaKey,
		Mimetype:      proto.String("image/jpeg"),
		FileEncSHA256: p.upload.FileEncSHA256,
		FileSHA256:    p.upload.FileSHA256,
		FileLength:    proto.Uint64(p.upload.FileLength),
		Width:         proto.Uint32(uint32(p.width)),
		Height:        proto.Uint32(uint32(p.height)),
		JPEGThumbnail: p.thumbnail,
	}
	if p.caption != "" {
		img.Caption = proto.String(p.caption)
	}
	if timer.Seconds > 0 {
		ci := &waE2E.ContextInfo{Expiration: proto.Uint32(timer.Seconds)}
		if timer.SettingTS > 0 {
			ci.EphemeralSettingTimestamp = proto.Int64(timer.SettingTS)
		}
		img.ContextInfo = ci
	}
	return &waE2E.Message{ImageMessage: img}
}

var _ whatsmeow.File = (*memFile)(nil)

// errPhotoTooLarge: a download went past its bound.
var errPhotoTooLarge = errors.New("photo too large")

// memFile is the in-memory file Whatsmeow downloads into and decrypts in
// place (whatsmeow.File). It refuses to grow past limit.
type memFile struct {
	data  []byte
	pos   int64
	limit int64
}

func (f *memFile) grow(end int64) error {
	if end > f.limit {
		return errPhotoTooLarge
	}
	if end > int64(len(f.data)) {
		if end > int64(cap(f.data)) {
			nd := make([]byte, end, max(end, min(2*int64(cap(f.data)), f.limit)))
			copy(nd, f.data)
			f.data = nd
		} else {
			f.data = f.data[:end]
		}
	}
	return nil
}

func (f *memFile) Write(p []byte) (int, error) {
	n, err := f.WriteAt(p, f.pos)
	f.pos += int64(n)
	return n, err
}

func (f *memFile) WriteAt(p []byte, off int64) (int, error) {
	if off < 0 {
		return 0, errPhotoUnusable
	}
	if err := f.grow(off + int64(len(p))); err != nil {
		return 0, err
	}
	return copy(f.data[off:], p), nil
}

func (f *memFile) Read(p []byte) (int, error) {
	n, err := f.ReadAt(p, f.pos)
	f.pos += int64(n)
	return n, err
}

func (f *memFile) ReadAt(p []byte, off int64) (int, error) {
	if off < 0 {
		return 0, errPhotoUnusable
	}
	if off >= int64(len(f.data)) {
		return 0, io.EOF
	}
	n := copy(p, f.data[off:])
	if n < len(p) {
		return n, io.EOF
	}
	return n, nil
}

func (f *memFile) Seek(offset int64, whence int) (int64, error) {
	var base int64
	switch whence {
	case io.SeekStart:
	case io.SeekCurrent:
		base = f.pos
	case io.SeekEnd:
		base = int64(len(f.data))
	default:
		return 0, errPhotoUnusable
	}
	if base+offset < 0 {
		return 0, errPhotoUnusable
	}
	f.pos = base + offset
	return f.pos, nil
}

func (f *memFile) Stat() (os.FileInfo, error) { return memFileInfo(len(f.data)), nil }

// memFileInfo is a memFile's size, all Whatsmeow asks of its Stat.
type memFileInfo int64

func (m memFileInfo) Name() string       { return "photo" }
func (m memFileInfo) Size() int64        { return int64(m) }
func (m memFileInfo) Mode() fs.FileMode  { return 0o600 }
func (m memFileInfo) ModTime() time.Time { return time.Time{} }
func (m memFileInfo) IsDir() bool        { return false }
func (m memFileInfo) Sys() any           { return nil }

func (f *memFile) Truncate(size int64) error {
	if size < 0 {
		return errPhotoUnusable
	}
	if size <= int64(len(f.data)) {
		clear(f.data[size:])
		f.data = f.data[:size]
		return nil
	}
	return f.grow(size)
}

// ---------------------------------------------------------------------------
// The protocol adapter

// photoGone reports a download error after which the photo cannot come:
// WhatsApp no longer has it, or what came failed a check.
func photoGone(err error) bool {
	return errors.Is(err, whatsmeow.ErrMediaDownloadFailedWith403) ||
		errors.Is(err, whatsmeow.ErrMediaDownloadFailedWith404) ||
		errors.Is(err, whatsmeow.ErrMediaDownloadFailedWith410) ||
		errors.Is(err, whatsmeow.ErrInvalidMediaHMAC) ||
		errors.Is(err, whatsmeow.ErrInvalidMediaSHA256) ||
		errors.Is(err, whatsmeow.ErrInvalidMediaEncSHA256) ||
		errors.Is(err, whatsmeow.ErrTooShortFile) ||
		errors.Is(err, errPhotoTooLarge) ||
		errors.Is(err, errPhotoUnusable)
}

func (a *protocolAdapter) photoClient() (waPhotoClient, error) {
	pc, ok := a.client.(waPhotoClient)
	if !ok {
		return nil, newProtocolError(protoErrUnsupportedClient, true)
	}
	return pc, nil
}

// DownloadPhoto fetches one photo by its stored reference.
func (a *protocolAdapter) DownloadPhoto(ctx context.Context, ref ProtocolPhotoRef) ([]byte, error) {
	if _, _, _, err := a.ensureReadyForNetwork(ctx); err != nil {
		return nil, err
	}
	pc, err := a.photoClient()
	if err != nil {
		return nil, err
	}
	return pc.DownloadPhoto(ctx, ref)
}

// UploadPhoto uploads a prepared photo. Nothing is sent: an upload alone
// shows nobody anything.
func (a *protocolAdapter) UploadPhoto(ctx context.Context, jpeg []byte) (whatsmeow.UploadResponse, error) {
	if _, _, _, err := a.ensureReadyForNetwork(ctx); err != nil {
		return whatsmeow.UploadResponse{}, err
	}
	pc, err := a.photoClient()
	if err != nil {
		return whatsmeow.UploadResponse{}, err
	}
	up, err := pc.UploadPhoto(ctx, jpeg)
	if err != nil {
		return whatsmeow.UploadResponse{}, err
	}
	if up.DirectPath == "" || len(up.MediaKey) != 32 || len(up.FileSHA256) != 32 || len(up.FileEncSHA256) != 32 {
		return whatsmeow.UploadResponse{}, newProtocolError(protoErrInvalidMessage, true)
	}
	return up, nil
}

func validPhotoCaption(caption string) bool {
	return caption == "" || isValidOutboundText(caption)
}

// SendDirectPhoto sends one uploaded photo to a direct chat, as
// SendDirectText sends a text.
func (a *protocolAdapter) SendDirectPhoto(ctx context.Context, target types.JID, msgID types.MessageID, p outgoingPhoto, timer disappearing) (ProtocolSendResult, error) {
	if !validPhotoCaption(p.caption) {
		return ProtocolSendResult{}, newProtocolError(protoErrInvalidMessage, true)
	}
	pc, err := a.photoClient()
	if err != nil {
		return ProtocolSendResult{}, err
	}
	return a.sendDirect(ctx, target, msgID, timer, func(ctx context.Context) (whatsmeow.SendResponse, error) {
		return pc.SendPhotoMessage(ctx, target, msgID, p, timer)
	})
}

// SendGroupPhoto sends one uploaded photo to a group, as SendGroupText
// sends a text.
func (a *protocolAdapter) SendGroupPhoto(ctx context.Context, groupJID types.JID, msgID types.MessageID, p outgoingPhoto) (ProtocolSendResult, error) {
	if !validPhotoCaption(p.caption) {
		return ProtocolSendResult{}, newProtocolError(protoErrInvalidMessage, true)
	}
	pc, err := a.photoClient()
	if err != nil {
		return ProtocolSendResult{}, err
	}
	return a.sendGroup(ctx, groupJID, msgID, func(ctx context.Context, timer disappearing) (whatsmeow.SendResponse, error) {
		return pc.SendPhotoMessage(ctx, groupJID, msgID, p, timer)
	})
}
