package main

import (
	"bytes"
	"encoding/binary"
	"errors"
	"image"
	"image/color"
	"image/jpeg"
	_ "image/png" // incoming photos are JPEG or, rarely, PNG
	"math"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

// Photo pictures: what Link does to a photo's bytes. Every photo a phone
// receives is a JPEG the contract allows (contract.ValidateWhatsAppPhoto):
// at most MaxWhatsAppPhotoBytes, 4096 pixels on an edge and 12 megapixels.
// A larger photo is scaled down here, never refused. Metadata that can
// identify a place or a camera (EXIF, XMP, IPTC, comments) never goes to a
// phone or to WhatsApp; the picture's orientation is applied instead.

const (
	// maxPhotoDownloadBytes bounds one downloaded photo (WhatsApp's own
	// "HD" photos stay well below it).
	maxPhotoDownloadBytes = 16 << 20
	// maxPhotoSourceEdge and maxPhotoSourcePixels bound a picture Link
	// decodes: checked from its header before any pixel is allocated.
	maxPhotoSourceEdge   = 16384
	maxPhotoSourcePixels = 32_000_000
	// The contract's limits for a photo on a phone.
	maxPhotoEdge   = 4096
	maxPhotoPixels = 12_000_000
	// photoThumbEdge is the longest edge of the preview that goes inside
	// a sent photo's message.
	photoThumbEdge = 72
)

// errPhotoUnusable: the bytes are no picture Link can show. It never
// carries anything of the picture.
var errPhotoUnusable = errors.New("photo unusable")

// photoForDevice turns a downloaded photo into the JPEG a phone gets.
// A JPEG within the limits passes with its metadata removed; anything else
// is decoded (after its header was checked) and encoded again.
func photoForDevice(data []byte) ([]byte, error) {
	if len(data) == 0 || len(data) > maxPhotoDownloadBytes {
		return nil, errPhotoUnusable
	}
	cfg, format, err := image.DecodeConfig(bytes.NewReader(data))
	if err != nil || (format != "jpeg" && format != "png") || !sourceSizeOK(cfg.Width, cfg.Height) {
		return nil, errPhotoUnusable
	}
	orient := 1
	if format == "jpeg" {
		orient = jpegOrientation(data)
	}
	img, _, err := image.Decode(bytes.NewReader(data))
	if err != nil {
		return nil, errPhotoUnusable
	}
	// A plain JPEG passes byte for byte; one with metadata loses it (a
	// trailer too); one stripping cannot vouch for is encoded again.
	if format == "jpeg" && orient == 1 && fitsPhoto(cfg.Width, cfg.Height) {
		if out, err := stripJPEGMetadata(data); err == nil && contract.ValidateWhatsAppPhoto(out) == nil {
			return out, nil
		}
	}
	return encodePhoto(img, orient)
}

// preparedPhoto is a photo a phone sent, ready for WhatsApp.
type preparedPhoto struct {
	jpeg          []byte
	width, height int
	thumbnail     []byte
}

// prepareOutgoingPhoto checks a photo a phone sent all the way through
// (the contract checks only its header) and readies it: without metadata,
// upright, and with a small preview for the recipients' chat list.
func prepareOutgoingPhoto(data []byte) (preparedPhoto, error) {
	if contract.ValidateWhatsAppPhoto(data) != nil {
		return preparedPhoto{}, errPhotoUnusable
	}
	img, err := jpeg.Decode(bytes.NewReader(data))
	if err != nil {
		return preparedPhoto{}, errPhotoUnusable
	}
	orient := jpegOrientation(data)
	var out []byte
	if orient == 1 {
		out, err = stripJPEGMetadata(data)
		if err != nil || contract.ValidateWhatsAppPhoto(out) != nil {
			out = nil
		}
	}
	if out == nil {
		if out, err = encodePhoto(img, orient); err != nil {
			return preparedPhoto{}, err
		}
	}
	cfg, err := jpeg.DecodeConfig(bytes.NewReader(out))
	if err != nil {
		return preparedPhoto{}, errPhotoUnusable
	}
	p := preparedPhoto{jpeg: out, width: cfg.Width, height: cfg.Height}
	tw, th := fitWithin(cfg.Width, cfg.Height, photoThumbEdge, photoThumbEdge*photoThumbEdge)
	var tb bytes.Buffer
	uw, uh := orientedSize(tw, th, orient)
	if err := jpeg.Encode(&tb, orientRGBA(downscale(img, uw, uh), orient), &jpeg.Options{Quality: 60}); err == nil {
		p.thumbnail = tb.Bytes()
	}
	return p, nil
}

func sourceSizeOK(w, h int) bool {
	return w >= 1 && h >= 1 && w <= maxPhotoSourceEdge && h <= maxPhotoSourceEdge && int64(w)*int64(h) <= maxPhotoSourcePixels
}

func fitsPhoto(w, h int) bool {
	return w >= 1 && h >= 1 && w <= maxPhotoEdge && h <= maxPhotoEdge && int64(w)*int64(h) <= maxPhotoPixels
}

// fitWithin scales w x h down (never up) to at most edge on each side and
// pixels in all, keeping the aspect ratio.
func fitWithin(w, h, edge, pixels int) (int, int) {
	scale := 1.0
	if m := max(w, h); m > edge {
		scale = float64(edge) / float64(m)
	}
	if p := float64(w) * float64(h) * scale * scale; p > float64(pixels) {
		scale *= math.Sqrt(float64(pixels) / p)
	}
	nw, nh := max(1, int(float64(w)*scale)), max(1, int(float64(h)*scale))
	for nw > edge || nh > edge || nw*nh > pixels {
		nw, nh = max(1, nw*99/100), max(1, nh*99/100)
	}
	return nw, nh
}

// orientedSize turns a size as shown into the size before the orientation
// is applied (EXIF orientations 5 to 8 swap the sides).
func orientedSize(w, h, orient int) (int, int) {
	if orient >= 5 {
		return h, w
	}
	return w, h
}

// encodePhoto encodes img upright within the contract's limits: scaled to
// fit, then at falling quality and, if still too large, smaller again.
func encodePhoto(img image.Image, orient int) ([]byte, error) {
	b := img.Bounds()
	sw, sh := orientedSize(b.Dx(), b.Dy(), orient)
	w, h := fitWithin(sw, sh, maxPhotoEdge, maxPhotoPixels)
	for range 6 {
		uw, uh := orientedSize(w, h, orient)
		pic := orientRGBA(downscale(img, uw, uh), orient)
		for _, q := range []int{85, 75, 65} {
			var buf bytes.Buffer
			if err := jpeg.Encode(&buf, pic, &jpeg.Options{Quality: q}); err != nil {
				return nil, errPhotoUnusable
			}
			if contract.ValidateWhatsAppPhoto(buf.Bytes()) == nil {
				return buf.Bytes(), nil
			}
		}
		w, h = max(1, w*3/4), max(1, h*3/4)
	}
	return nil, errPhotoUnusable
}

// downscale resamples src to dw x dh (at most its own size) by averaging
// each output pixel's area of the source, composited over white.
func downscale(src image.Image, dw, dh int) *image.RGBA {
	b := src.Bounds()
	sw, sh := b.Dx(), b.Dy()
	dw, dh = min(max(dw, 1), sw), min(max(dh, 1), sh)
	dst := image.NewRGBA(image.Rect(0, 0, dw, dh))
	col := make([]int, sw)
	for x := range sw {
		col[x] = x * dw / sw
	}
	acc := make([]uint64, dw*4)
	row := -1
	flush := func() {
		if row < 0 {
			return
		}
		off := dst.PixOffset(0, row)
		for x := range dw {
			n := acc[x*4+3]
			if n == 0 {
				n = 1
			}
			for c := range 3 {
				dst.Pix[off+x*4+c] = uint8((acc[x*4+c] + n/2) / n)
			}
			dst.Pix[off+x*4+3] = 0xff
		}
		clear(acc)
	}
	for sy := range sh {
		if r := sy * dh / sh; r != row {
			flush()
			row = r
		}
		y := b.Min.Y + sy
		for sx := range sw {
			r, g, bl := pixelOverWhite(src, b.Min.X+sx, y)
			i := col[sx] * 4
			acc[i] += uint64(r)
			acc[i+1] += uint64(g)
			acc[i+2] += uint64(bl)
			acc[i+3]++
		}
	}
	flush()
	return dst
}

// pixelOverWhite reads one pixel as 8-bit RGB over a white background,
// with fast paths for the pictures JPEG and PNG decode to.
func pixelOverWhite(src image.Image, x, y int) (uint8, uint8, uint8) {
	switch p := src.(type) {
	case *image.YCbCr:
		yi, ci := p.YOffset(x, y), p.COffset(x, y)
		return color.YCbCrToRGB(p.Y[yi], p.Cb[ci], p.Cr[ci])
	case *image.Gray:
		v := p.Pix[p.PixOffset(x, y)]
		return v, v, v
	case *image.NRGBA:
		i := p.PixOffset(x, y)
		a := uint32(p.Pix[i+3])
		over := func(c uint8) uint8 { return uint8((uint32(c)*a + 255*(255-a) + 127) / 255) }
		return over(p.Pix[i]), over(p.Pix[i+1]), over(p.Pix[i+2])
	case *image.RGBA:
		i := p.PixOffset(x, y)
		w := 255 - p.Pix[i+3]
		return p.Pix[i] + w, p.Pix[i+1] + w, p.Pix[i+2] + w
	}
	r, g, b, a := src.At(x, y).RGBA()
	w := (0xffff - a) >> 8
	return uint8(r>>8 + w), uint8(g>>8 + w), uint8(b>>8 + w)
}

// orientRGBA applies an EXIF orientation (1 to 8) to img.
func orientRGBA(img *image.RGBA, orient int) *image.RGBA {
	if orient <= 1 || orient > 8 {
		return img
	}
	w, h := img.Bounds().Dx(), img.Bounds().Dy()
	ow, oh := orientedSize(w, h, orient)
	out := image.NewRGBA(image.Rect(0, 0, ow, oh))
	for y := range h {
		for x := range w {
			var dx, dy int
			switch orient {
			case 2: // mirrored
				dx, dy = w-1-x, y
			case 3: // turned half way
				dx, dy = w-1-x, h-1-y
			case 4: // mirrored upside down
				dx, dy = x, h-1-y
			case 5: // mirrored along the main diagonal
				dx, dy = y, x
			case 6: // turned a quarter clockwise
				dx, dy = h-1-y, x
			case 7: // mirrored along the other diagonal
				dx, dy = h-1-y, w-1-x
			case 8: // turned a quarter anticlockwise
				dx, dy = y, w-1-x
			}
			si, di := img.PixOffset(x, y), out.PixOffset(dx, dy)
			copy(out.Pix[di:di+4], img.Pix[si:si+4])
		}
	}
	return out
}

// jpegSegments walks a JPEG's marker segments up to the start of its
// image data. visit gets each segment's marker and whole bytes (marker
// included); it reports the offset where the image data starts.
func jpegSegments(data []byte, visit func(marker byte, seg []byte)) (int, error) {
	if len(data) < 4 || data[0] != 0xff || data[1] != 0xd8 {
		return 0, errPhotoUnusable
	}
	i := 2
	for i+4 <= len(data) {
		if data[i] != 0xff {
			return 0, errPhotoUnusable
		}
		marker := data[i+1]
		switch {
		case marker == 0xff: // fill byte
			i++
			continue
		case marker == 0xda: // start of scan: the image data follows
			return i, nil
		case marker == 0x01 || (marker >= 0xd0 && marker <= 0xd8) || marker == 0xd9:
			return 0, errPhotoUnusable // no standalone marker belongs here
		}
		n := int(binary.BigEndian.Uint16(data[i+2:]))
		if n < 2 || i+2+n > len(data) {
			return 0, errPhotoUnusable
		}
		visit(marker, data[i:i+2+n])
		i += 2 + n
	}
	return 0, errPhotoUnusable
}

// stripJPEGMetadata removes everything that is not needed to show the
// picture, anywhere in the file: EXIF and XMP (APP1), IPTC (APP13),
// comments and the other application segments, before the first scan or
// between scans, and whatever follows the end of the image (a camera's
// trailer, a motion photo's video). JFIF (APP0), an ICC colour profile
// (APP2) and Adobe's colour transform (APP14) stay; so does every other
// segment and the image data, byte for byte. A file without metadata comes
// back unchanged. Anything unusual (a stray or unknown marker, no end of
// image) is an error: the caller then encodes the picture again rather
// than pass on what it could not read.
func stripJPEGMetadata(data []byte) ([]byte, error) {
	if len(data) < 4 || data[0] != 0xff || data[1] != 0xd8 {
		return nil, errPhotoUnusable
	}
	out := make([]byte, 0, len(data))
	out = append(out, 0xff, 0xd8)
	i, scans := 2, 0
	for {
		if i+2 > len(data) || data[i] != 0xff {
			return nil, errPhotoUnusable
		}
		marker := data[i+1]
		switch {
		case marker == 0xff: // fill byte
			i++
			continue
		case marker == 0xd9: // end of image: nothing after it goes on
			if scans == 0 {
				return nil, errPhotoUnusable
			}
			return append(out, 0xff, 0xd9), nil
		case marker == 0x00 || marker == 0x01 || (marker >= 0xd0 && marker <= 0xd8):
			return nil, errPhotoUnusable // no standalone marker belongs here
		case marker == 0xc8 || (marker >= 0xf0 && marker <= 0xfd):
			return nil, errPhotoUnusable // a reserved extension: encode again instead
		}
		if i+4 > len(data) {
			return nil, errPhotoUnusable
		}
		n := int(binary.BigEndian.Uint16(data[i+2:]))
		if n < 2 || i+2+n > len(data) {
			return nil, errPhotoUnusable
		}
		seg := data[i : i+2+n]
		i += 2 + n
		if keepJPEGSegment(marker, seg[4:]) {
			out = append(out, seg...)
		}
		if marker != 0xda {
			continue
		}
		// Start of scan: its entropy-coded data runs to the next marker
		// other than a stuffed 0xFF00 or a restart marker.
		scans++
		j := i
		for {
			if j+1 >= len(data) {
				return nil, errPhotoUnusable
			}
			if data[j] == 0xff {
				next := data[j+1]
				if next == 0x00 || (next >= 0xd0 && next <= 0xd7) {
					j += 2
					continue
				}
				if next != 0xff {
					break
				}
			}
			j++
		}
		out = append(out, data[i:j]...)
		i = j
	}
}

// keepJPEGSegment reports whether a segment is needed to show the picture.
func keepJPEGSegment(marker byte, payload []byte) bool {
	switch {
	case marker == 0xfe: // comment
		return false
	case marker >= 0xe0 && marker <= 0xef:
		return marker == 0xe0 || marker == 0xee ||
			(marker == 0xe2 && bytes.HasPrefix(payload, []byte("ICC_PROFILE\x00")))
	}
	return true
}

// jpegOrientation reads the EXIF orientation (1 to 8) of a JPEG: 1 when it
// has none or it cannot be read.
func jpegOrientation(data []byte) int {
	orient := 1
	_, _ = jpegSegments(data, func(marker byte, seg []byte) {
		if marker != 0xe1 || orient != 1 {
			return
		}
		if o := exifOrientation(seg[4:]); o >= 1 && o <= 8 {
			orient = o
		}
	})
	return orient
}

func exifOrientation(p []byte) int {
	if !bytes.HasPrefix(p, []byte("Exif\x00\x00")) {
		return 0
	}
	t := p[6:]
	if len(t) < 8 {
		return 0
	}
	var bo binary.ByteOrder
	switch string(t[:2]) {
	case "II":
		bo = binary.LittleEndian
	case "MM":
		bo = binary.BigEndian
	default:
		return 0
	}
	if bo.Uint16(t[2:]) != 42 {
		return 0
	}
	ifd := int(bo.Uint32(t[4:]))
	if ifd < 8 || ifd+2 > len(t) {
		return 0
	}
	n := int(bo.Uint16(t[ifd:]))
	for k := range min(n, 512) {
		e := ifd + 2 + 12*k
		if e+12 > len(t) {
			return 0
		}
		if bo.Uint16(t[e:]) == 0x0112 && bo.Uint16(t[e+2:]) == 3 { // Orientation, SHORT
			return int(bo.Uint16(t[e+8:]))
		}
	}
	return 0
}
