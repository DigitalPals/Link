package main

import (
	"context"
	"errors"
	"sync"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

// The bridge's photo operations: photo (one photo message's JPEG, from the
// cache or downloaded on demand) and send_photo (bridgeSendPhoto in
// service_bridge.go). Only a linked session whose history is open reads a
// photo, as for every other read; a photo goes to a phone only while the
// link that stored it is still the current one.

const (
	// photoWorkers bounds the photos decoded, scaled and uploaded or
	// downloaded at once; maxPhotoFetches the downloads waiting for one.
	photoWorkers         = 2
	maxPhotoFetches      = 8
	photoDownloadTimeout = 30 * time.Second
	photoUploadTimeout   = 30 * time.Second
)

// reservedPhoto is an uploaded photo a send commits: its reference and the
// JPEG as sent (the cache) and what its message says.
type reservedPhoto struct {
	ref  ProtocolPhotoRef
	jpeg []byte
	out  outgoingPhoto
}

// photoFetcher runs one download per photo at a time, however many
// requests ask for it, and bounds the work on photos.
type photoFetcher struct {
	slots chan struct{}
	mu    sync.Mutex
	calls map[contract.WhatsAppMessageID]*photoCall
}

type photoCall struct {
	done chan struct{}
	jpeg []byte
	err  error
}

func newPhotoFetcher() *photoFetcher {
	return &photoFetcher{slots: make(chan struct{}, photoWorkers), calls: map[contract.WhatsAppMessageID]*photoCall{}}
}

func (f *photoFetcher) acquire(ctx context.Context) (func(), error) {
	select {
	case f.slots <- struct{}{}:
		return func() { <-f.slots }, nil
	case <-ctx.Done():
		return nil, &bridgeErr{code: contract.ErrWhatsAppUnavailable, retryAfter: 1}
	}
}

// bridgePhoto answers one photo message's JPEG.
func (s *service) bridgePhoto(ctx context.Context, id contract.WhatsAppMessageID) (contract.WhatsAppPhoto, error) {
	gen := s.inbox.generation()
	if err := s.requireHistory(); err != nil {
		return contract.WhatsAppPhoto{}, err
	}
	p, ok, err := s.inbox.photo(ctx, id)
	if err != nil {
		return contract.WhatsAppPhoto{}, err
	}
	if !ok {
		return contract.WhatsAppPhoto{}, bErr(contract.ErrNotFound)
	}
	jpeg := p.jpeg
	if jpeg == nil || contract.ValidateWhatsAppPhoto(jpeg) != nil {
		if jpeg, err = s.fetchPhoto(ctx, gen, id, p.ref); err != nil {
			return contract.WhatsAppPhoto{}, err
		}
	}
	// The link may have ended while the photo came.
	if err := s.requireHistory(); err != nil {
		return contract.WhatsAppPhoto{}, err
	}
	if s.inbox.generation() != gen {
		return contract.WhatsAppPhoto{}, bErr(contract.ErrWhatsAppNotLinked)
	}
	return contract.WhatsAppPhoto{JPEG: jpeg}, nil
}

// fetchPhoto downloads a photo, or joins the download already running.
// The download goes on when the request gives up, so asking again finds
// the photo cached.
func (s *service) fetchPhoto(ctx context.Context, gen uint64, id contract.WhatsAppMessageID, ref ProtocolPhotoRef) ([]byte, error) {
	f := s.photos
	f.mu.Lock()
	c := f.calls[id]
	if c == nil {
		if len(f.calls) >= maxPhotoFetches || !s.startWork() {
			f.mu.Unlock()
			return nil, &bridgeErr{code: contract.ErrWhatsAppUnavailable, retryAfter: 2}
		}
		c = &photoCall{done: make(chan struct{})}
		f.calls[id] = c
		go func() {
			defer s.wg.Done()
			c.jpeg, c.err = s.downloadPhoto(gen, id, ref)
			f.mu.Lock()
			delete(f.calls, id)
			f.mu.Unlock()
			close(c.done)
		}()
	}
	f.mu.Unlock()
	select {
	case <-c.done:
		return c.jpeg, c.err
	case <-ctx.Done():
		return nil, &bridgeErr{code: contract.ErrWhatsAppUnavailable, retryAfter: 2}
	}
}

// downloadPhoto downloads, checks and scales one photo and caches it. A
// photo WhatsApp no longer has, or that fails its checks, is forgotten:
// the message stays as a placeholder and the answer is not_found.
func (s *service) downloadPhoto(gen uint64, id contract.WhatsAppMessageID, ref ProtocolPhotoRef) ([]byte, error) {
	ctx, cancel := context.WithTimeout(s.lifeCtx, photoDownloadTimeout)
	defer cancel()
	lc, err := s.dispatchable()
	if err != nil {
		var be *bridgeErr
		if errors.As(err, &be) && be.code == contract.ErrWhatsAppCannotSend {
			return nil, bErr(contract.ErrWhatsAppUnavailable) // not connected now
		}
		return nil, err
	}
	if lc.gen != gen {
		return nil, bErr(contract.ErrWhatsAppNotLinked)
	}
	release, err := s.photos.acquire(ctx)
	if err != nil {
		return nil, err
	}
	defer release()
	data, err := lc.adapter.DownloadPhoto(ctx, ref)
	var out []byte
	if err == nil {
		out, err = photoForDevice(data)
	}
	if err != nil {
		if !photoGone(err) {
			return nil, bErr(contract.ErrWhatsAppUnavailable)
		}
		if derr := s.inbox.dropPhoto(context.Background(), gen, id); derr != nil {
			return nil, staleAsNotLinked(derr)
		}
		return nil, bErr(contract.ErrNotFound)
	}
	ok, err := s.inbox.cachePhoto(context.Background(), gen, id, out)
	if err != nil {
		return nil, staleAsNotLinked(err)
	}
	if !ok {
		return nil, bErr(contract.ErrNotFound) // revoked, expired or deleted meanwhile
	}
	return out, nil
}

func staleAsNotLinked(err error) error {
	if errors.Is(err, errInboxStale) {
		return bErr(contract.ErrWhatsAppNotLinked)
	}
	return bErr(contract.ErrWhatsAppUnavailable)
}

// preparePhotoSend checks and readies a photo a phone sends and uploads it.
func (s *service) preparePhotoSend(ctx context.Context, lc liveClient, jpeg []byte, caption string) (*reservedPhoto, error) {
	release, err := s.photos.acquire(ctx)
	if err != nil {
		return nil, err
	}
	defer release()
	p, err := prepareOutgoingPhoto(jpeg)
	if err != nil {
		return nil, bField("jpeg")
	}
	if !validPhotoCaption(caption) {
		return nil, bField("text")
	}
	uctx, cancel := context.WithTimeout(ctx, photoUploadTimeout)
	up, err := lc.adapter.UploadPhoto(uctx, p.jpeg)
	cancel()
	if err != nil {
		return nil, bErr(contract.ErrWhatsAppUnavailable)
	}
	length := up.FileLength
	if length == 0 {
		length = uint64(len(p.jpeg))
	}
	return &reservedPhoto{
		ref: ProtocolPhotoRef{
			DirectPath: up.DirectPath, MediaKey: up.MediaKey, FileSHA256: up.FileSHA256, FileEncSHA256: up.FileEncSHA256,
			FileLength: length, Mimetype: "image/jpeg",
		},
		jpeg: p.jpeg,
		out:  outgoingPhoto{upload: up, caption: caption, width: p.width, height: p.height, thumbnail: p.thumbnail},
	}, nil
}
