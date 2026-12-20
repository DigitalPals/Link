package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"time"

	"golang.org/x/sys/unix"
)

const (
	pathStatus   = "/v1/status"
	pathQR       = "/v1/qr"
	pathSendTest = "/v1/send-test"
)

var pngMagicHeader = []byte{0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n'}

type errorResponse struct {
	Error ErrorCode `json:"error"`
}

type peerCredListener struct {
	*net.UnixListener
	allowedUID uint32
}

func (l *peerCredListener) Accept() (net.Conn, error) {
	for {
		conn, err := l.UnixListener.AcceptUnix()
		if err != nil {
			return nil, err
		}
		if err := verifyPeerUID(conn, l.allowedUID); err != nil {
			_ = conn.Close()
			continue
		}
		return conn, nil
	}
}

func verifyPeerUID(conn *net.UnixConn, allowedUID uint32) error {
	raw, err := conn.SyscallConn()
	if err != nil {
		return newAPIError(403, ErrCodeUnauthorized)
	}
	var cred *unix.Ucred
	var sockErr error
	ctrlErr := raw.Control(func(fd uintptr) {
		cred, sockErr = unix.GetsockoptUcred(int(fd), unix.SOL_SOCKET, unix.SO_PEERCRED)
	})
	if ctrlErr != nil || sockErr != nil || cred == nil {
		return newAPIError(403, ErrCodeUnauthorized)
	}
	if cred.Uid != allowedUID {
		return newAPIError(403, ErrCodeUnauthorized)
	}
	return nil
}

type controlServer struct {
	socketPath string
	listener   *peerCredListener
	httpServer *http.Server
}

func startControlServer(socketPath string, allowedUID uint32, svc *service) (*controlServer, error) {
	if err := prepareSocketPath(socketPath); err != nil {
		return nil, err
	}
	absSock, err := filepath.Abs(socketPath)
	if err != nil {
		return nil, newAPIError(500, ErrCodeInvalidPermissions)
	}
	addr, err := net.ResolveUnixAddr("unix", absSock)
	if err != nil {
		return nil, newAPIError(500, ErrCodeSocket)
	}
	unixLis, err := net.ListenUnix("unix", addr)
	if err != nil {
		return nil, newAPIError(500, ErrCodeSocket)
	}
	// Do not let Close() unlink an arbitrary path if we manage removal carefully,
	// and tighten socket mode immediately to 0600 inside the 0700 runtime dir.
	unixLis.SetUnlinkOnClose(false)
	if err := os.Chmod(absSock, 0o600); err != nil {
		_ = unixLis.Close()
		_ = os.Remove(absSock)
		return nil, newAPIError(500, ErrCodeInvalidPermissions)
	}
	info, err := os.Lstat(absSock)
	if err != nil || info.Mode()&os.ModeSocket == 0 || info.Mode().Perm() != 0o600 {
		_ = unixLis.Close()
		_ = os.Remove(absSock)
		return nil, newAPIError(500, ErrCodeInvalidPermissions)
	}
	st, ok := info.Sys().(*syscall.Stat_t)
	if !ok || st.Uid != uint32(os.Geteuid()) {
		_ = unixLis.Close()
		_ = os.Remove(absSock)
		return nil, newAPIError(500, ErrCodeInvalidPermissions)
	}

	pcl := &peerCredListener{
		UnixListener: unixLis,
		allowedUID:   allowedUID,
	}
	srv := &http.Server{
		Handler:           newControlHandler(svc),
		ErrorLog:          log.New(io.Discard, "", 0),
		ReadHeaderTimeout: 5 * time.Second,
		ReadTimeout:       10 * time.Second,
		WriteTimeout:      120 * time.Second,
		IdleTimeout:       30 * time.Second,
	}
	cs := &controlServer{
		socketPath: absSock,
		listener:   pcl,
		httpServer: srv,
	}
	go func() {
		_ = srv.Serve(pcl)
	}()
	return cs, nil
}

func (c *controlServer) Shutdown(ctx context.Context) error {
	if c == nil {
		return nil
	}
	err := c.httpServer.Shutdown(ctx)
	if info, lerr := os.Lstat(c.socketPath); lerr == nil && info.Mode()&os.ModeSocket != 0 {
		_ = os.Remove(c.socketPath)
	}
	return err
}

func newControlHandler(svc *service) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "no-store")
		w.Header().Set("X-Content-Type-Options", "nosniff")

		switch r.URL.Path {
		case pathStatus:
			if r.Method != http.MethodGet {
				writeErrorJSON(w, http.StatusMethodNotAllowed, ErrCodeInvalidRequest)
				return
			}
			writeJSON(w, http.StatusOK, svc.Status())

		case pathQR:
			if r.Method != http.MethodPost {
				writeErrorJSON(w, http.StatusMethodNotAllowed, ErrCodeInvalidRequest)
				return
			}
			timeout := defaultQRTimeout
			if rawMS := r.URL.Query().Get("timeout_ms"); rawMS != "" {
				ms, err := strconv.ParseInt(rawMS, 10, 64)
				if err != nil || ms <= 0 {
					writeErrorJSON(w, http.StatusBadRequest, ErrCodeInvalidRequest)
					return
				}
				timeout = time.Duration(ms) * time.Millisecond
				if timeout > maxQRTimeout {
					timeout = maxQRTimeout
				}
			}
			qrCtx, cancel := context.WithTimeout(r.Context(), timeout)
			pngBytes, err := svc.GetQRPNG(qrCtx)
			cancel()
			if err != nil {
				if ae, ok := asAPIError(err); ok {
					writeErrorJSON(w, ae.HTTPStatus, ae.Code)
					return
				}
				writeErrorJSON(w, http.StatusInternalServerError, ErrCodeInternal)
				return
			}
			if !bytes.HasPrefix(pngBytes, pngMagicHeader) {
				writeErrorJSON(w, http.StatusInternalServerError, ErrCodeInternal)
				return
			}
			w.Header().Set("Content-Type", "image/png")
			w.Header().Set("Content-Length", strconv.Itoa(len(pngBytes)))
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write(pngBytes)

		case pathSendTest:
			if r.Method != http.MethodPost {
				writeErrorJSON(w, http.StatusMethodNotAllowed, ErrCodeInvalidRequest)
				return
			}
			r.Body = http.MaxBytesReader(w, r.Body, maxControlBodyBytes)
			dec := json.NewDecoder(r.Body)
			dec.DisallowUnknownFields()
			var req SendTestRequest
			if err := dec.Decode(&req); err != nil {
				writeErrorJSON(w, http.StatusBadRequest, ErrCodeInvalidRequest)
				return
			}
			var trailing any
			if err := dec.Decode(&trailing); !errors.Is(err, io.EOF) {
				writeErrorJSON(w, http.StatusBadRequest, ErrCodeInvalidRequest)
				return
			}
			wait := defaultReceiptWait
			if req.WaitMS < 0 {
				writeErrorJSON(w, http.StatusBadRequest, ErrCodeInvalidRequest)
				return
			}
			if req.WaitMS > 0 {
				wait = time.Duration(req.WaitMS) * time.Millisecond
				if wait > maxReceiptWait {
					wait = maxReceiptWait
				}
			}
			res, err := svc.SendTest(r.Context(), req.Recipient, wait)
			if err != nil {
				if ae, ok := asAPIError(err); ok {
					if ae.Code == ErrCodeDuplicateBlocked || ae.Code == ErrCodeSendUncertain {
						writeJSON(w, ae.HTTPStatus, res)
						return
					}
					writeErrorJSON(w, ae.HTTPStatus, ae.Code)
					return
				}
				writeErrorJSON(w, http.StatusInternalServerError, ErrCodeInternal)
				return
			}
			writeJSON(w, http.StatusOK, res)

		default:
			writeErrorJSON(w, http.StatusNotFound, ErrCodeInvalidRequest)
		}
	})
}

func writeJSON(w http.ResponseWriter, status int, payload any) {
	body, err := json.Marshal(payload)
	if err != nil {
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(http.StatusInternalServerError)
		_, _ = w.Write([]byte(`{"error":"internal_error"}`))
		return
	}
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_, _ = w.Write(body)
}

func writeErrorJSON(w http.ResponseWriter, status int, code ErrorCode) {
	writeJSON(w, status, errorResponse{Error: code})
}

// unixHTTPClient returns an HTTP client that dials exclusively over a local Unix socket.
func unixHTTPClient(socketPath string, timeout time.Duration) *http.Client {
	transport := &http.Transport{
		DialContext: func(ctx context.Context, _, _ string) (net.Conn, error) {
			var d net.Dialer
			return d.DialContext(ctx, "unix", socketPath)
		},
		DisableKeepAlives: true,
	}
	return &http.Client{
		Transport: transport,
		Timeout:   timeout,
	}
}

func decodeAPIErrorBody(status int, body []byte) *apiError {
	var er errorResponse
	if json.Unmarshal(body, &er) == nil && er.Error != "" {
		return newAPIError(status, er.Error)
	}
	return newAPIError(status, ErrCodeSocket)
}

func clientGetStatus(ctx context.Context, socketPath string) (StatusResponse, error) {
	hc := unixHTTPClient(socketPath, 10*time.Second)
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, "http://link-whatsapp.unix"+pathStatus, nil)
	if err != nil {
		return StatusResponse{}, newAPIError(500, ErrCodeSocket)
	}
	resp, err := hc.Do(req)
	if err != nil {
		return StatusResponse{}, newAPIError(503, ErrCodeSocket)
	}
	defer resp.Body.Close()

	body, err := io.ReadAll(io.LimitReader(resp.Body, 4096))
	if err != nil {
		return StatusResponse{}, newAPIError(502, ErrCodeSocket)
	}
	if resp.StatusCode != http.StatusOK {
		return StatusResponse{}, decodeAPIErrorBody(resp.StatusCode, body)
	}
	var out StatusResponse
	if err := json.Unmarshal(body, &out); err != nil {
		return StatusResponse{}, newAPIError(502, ErrCodeSocket)
	}
	return out, nil
}

func clientGetQRPNG(ctx context.Context, socketPath string, timeout time.Duration) ([]byte, error) {
	if timeout <= 0 {
		timeout = defaultQRTimeout
	}
	if timeout > maxQRTimeout {
		timeout = maxQRTimeout
	}
	hc := unixHTTPClient(socketPath, timeout+5*time.Second)
	u := "http://link-whatsapp.unix" + pathQR + "?timeout_ms=" + strconv.FormatInt(timeout.Milliseconds(), 10)
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, u, nil)
	if err != nil {
		return nil, newAPIError(500, ErrCodeSocket)
	}
	resp, err := hc.Do(req)
	if err != nil {
		return nil, newAPIError(503, ErrCodeSocket)
	}
	defer resp.Body.Close()

	// A 512x512 QR PNG is only a few KB; cap cleanly at 1 MiB.
	body, err := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if err != nil {
		return nil, newAPIError(502, ErrCodeSocket)
	}
	if resp.StatusCode != http.StatusOK {
		return nil, decodeAPIErrorBody(resp.StatusCode, body)
	}
	ct := resp.Header.Get("Content-Type")
	if !strings.HasPrefix(ct, "image/png") || !bytes.HasPrefix(body, pngMagicHeader) {
		return nil, newAPIError(502, ErrCodeInternal)
	}
	return body, nil
}

func clientSendTest(ctx context.Context, socketPath, recipient string, wait time.Duration) (SendTestResponse, error) {
	if wait <= 0 {
		wait = defaultReceiptWait
	}
	if wait > maxReceiptWait {
		wait = maxReceiptWait
	}
	payload, err := json.Marshal(SendTestRequest{
		Recipient: recipient,
		WaitMS:    wait.Milliseconds(),
	})
	if err != nil {
		return SendTestResponse{}, newAPIError(500, ErrCodeInternal)
	}
	hc := unixHTTPClient(socketPath, defaultSendTimeout+wait+10*time.Second)
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, "http://link-whatsapp.unix"+pathSendTest, bytes.NewReader(payload))
	if err != nil {
		return SendTestResponse{}, newAPIError(500, ErrCodeSocket)
	}
	req.Header.Set("Content-Type", "application/json")
	resp, err := hc.Do(req)
	if err != nil {
		return SendTestResponse{}, newAPIError(503, ErrCodeSocket)
	}
	defer resp.Body.Close()

	body, err := io.ReadAll(io.LimitReader(resp.Body, 4096))
	if err != nil {
		return SendTestResponse{}, newAPIError(502, ErrCodeSocket)
	}
	if resp.StatusCode == http.StatusOK {
		var out SendTestResponse
		if err := json.Unmarshal(body, &out); err != nil {
			return SendTestResponse{}, newAPIError(502, ErrCodeSocket)
		}
		return out, nil
	}
	var res SendTestResponse
	if json.Unmarshal(body, &res) == nil && res.Status != "" {
		switch res.Status {
		case string(ErrCodeDuplicateBlocked):
			return res, newAPIError(resp.StatusCode, ErrCodeDuplicateBlocked)
		case string(TestSendUncertain):
			return res, newAPIError(resp.StatusCode, ErrCodeSendUncertain)
		}
	}
	return SendTestResponse{}, decodeAPIErrorBody(resp.StatusCode, body)
}
