package receptionist

import (
	"encoding/binary"
	"errors"
	"fmt"
)

// DecodeWAV16k reads a 16-bit mono PCM WAV at 16 kHz, or at 24 kHz
// (converted), and returns 16 kHz little-endian samples.
func DecodeWAV16k(b []byte) ([]byte, error) {
	if len(b) < 12 || string(b[:4]) != "RIFF" || string(b[8:12]) != "WAVE" {
		return nil, errors.New("not a WAV file")
	}
	var rate, channels, bits int
	var data []byte
	for p := 12; p+8 <= len(b); {
		id, size := string(b[p:p+4]), int(binary.LittleEndian.Uint32(b[p+4:]))
		if size < 0 || size > len(b) {
			size = len(b)
		}
		body := b[p+8 : min(p+8+size, len(b))]
		switch id {
		case "fmt ":
			if len(body) < 16 || binary.LittleEndian.Uint16(body) != 1 {
				return nil, errors.New("not PCM")
			}
			channels = int(binary.LittleEndian.Uint16(body[2:]))
			rate = int(binary.LittleEndian.Uint32(body[4:]))
			bits = int(binary.LittleEndian.Uint16(body[14:]))
		case "data":
			data = body
		}
		p += 8 + size + size%2
	}
	if channels != 1 || bits != 16 {
		return nil, fmt.Errorf("need 16-bit mono, got %d channels of %d bits", channels, bits)
	}
	data = data[:len(data)&^1]
	switch rate {
	case 16000:
		return data, nil
	case 24000:
		return NewResampler().Process(data), nil
	}
	return nil, fmt.Errorf("need 16 or 24 kHz, got %d Hz (convert with ffmpeg -ar 16000 -ac 1)", rate)
}

// EncodeWAV16k wraps 16 kHz 16-bit samples (channels interleaved) in a WAV
// header.
func EncodeWAV16k(channels int, pcm []byte) []byte {
	return EncodeWAV(LineRate, channels, pcm)
}

// EncodeWAV wraps 16-bit samples at rate Hz (channels interleaved) in a
// WAV header.
func EncodeWAV(rate, channels int, pcm []byte) []byte {
	h := make([]byte, 44, 44+len(pcm))
	copy(h, "RIFF")
	binary.LittleEndian.PutUint32(h[4:], uint32(36+len(pcm)))
	copy(h[8:], "WAVEfmt ")
	binary.LittleEndian.PutUint32(h[16:], 16)
	binary.LittleEndian.PutUint16(h[20:], 1)
	binary.LittleEndian.PutUint16(h[22:], uint16(channels))
	binary.LittleEndian.PutUint32(h[24:], uint32(rate))
	binary.LittleEndian.PutUint32(h[28:], uint32(2*rate*channels))
	binary.LittleEndian.PutUint16(h[32:], uint16(2*channels))
	binary.LittleEndian.PutUint16(h[34:], 16)
	copy(h[36:], "data")
	binary.LittleEndian.PutUint32(h[40:], uint32(len(pcm)))
	return append(h, pcm...)
}
