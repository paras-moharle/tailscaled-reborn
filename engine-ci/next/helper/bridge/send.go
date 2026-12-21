package bridge

import (
	"bufio"
	"context"
	"encoding/binary"
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/http"
	"net/url"
	"strings"
	"sync/atomic"
	"time"
)

const local = "http://local-tailscaled.sock/localapi/v0/"
const socket = "/data/adb/tailscale/tailscaled.sock"

type selection struct {
	SelfID, Tailnet, StableTailnetID, PeerID, Name string
	UserID                                         int64
	Size                                           int64
}

// The small length prefixes apply only to the app-to-root pipe. An interrupted
// provider must never turn a partial read into a successful unknown-size upload.
type stream struct {
	r          *bufio.Reader
	remaining  uint32
	size, sent int64
	complete   atomic.Bool
}

func (s *stream) Read(p []byte) (int, error) {
	if s.complete.Load() {
		return 0, io.EOF
	}
	if s.remaining == 0 {
		if binary.Read(s.r, binary.BigEndian, &s.remaining) != nil {
			return 0, io.ErrUnexpectedEOF
		}
		if s.remaining == 0 {
			if s.size >= 0 && s.sent != s.size {
				return 0, io.ErrUnexpectedEOF
			}
			s.complete.Store(true)
			return 0, io.EOF
		}
		if s.remaining > 65536 || s.size >= 0 && int64(s.remaining) > s.size-s.sent {
			return 0, errUnsafe
		}
	}
	n, e := s.r.Read(p[:min(len(p), int(s.remaining))])
	s.remaining -= uint32(n)
	s.sent += int64(n)
	if e == io.EOF {
		e = io.ErrUnexpectedEOF
	}
	return n, e
}

func eligible(b []byte, q selection) bool {
	var s struct {
		BackendState   string
		CurrentTailnet *struct{ Name, StableID string }
		Self           *struct {
			ID     string
			UserID int64
		}
		Peer map[string]struct {
			ID             string
			Online         bool
			TaildropTarget int
		}
	}
	if json.Unmarshal(b, &s) != nil || s.BackendState != "Running" || s.CurrentTailnet == nil || s.Self == nil ||
		q.SelfID == "" || q.SelfID != s.Self.ID || q.UserID <= 0 || q.UserID != s.Self.UserID ||
		q.Tailnet == "" || q.Tailnet != s.CurrentTailnet.Name || q.StableTailnetID != s.CurrentTailnet.StableID ||
		q.PeerID == q.SelfID || !basenameOK(q.PeerID) {
		return false
	}
	found := false
	for _, p := range s.Peer {
		if p.ID == q.PeerID {
			if found || !p.Online || (p.TaildropTarget != 0 && p.TaildropTarget != 1) {
				return false
			}
			found = true
		}
	}
	return found
}

func send(ctx context.Context, path string, input io.Reader) error {
	release, lockErr := acquire(path, "transfer", true)
	if lockErr != nil {
		return lockErr
	}
	defer release()
	r := bufio.NewReaderSize(input, 8192)
	line, err := r.ReadSlice('\n')
	if err != nil {
		return errUnsafe
	}
	var q selection
	dec := json.NewDecoder(strings.NewReader(string(line)))
	dec.DisallowUnknownFields()
	if dec.Decode(&q) != nil || dec.Decode(new(any)) != io.EOF || !basenameOK(q.Name) || q.Size < -1 {
		return errUnsafe
	}
	transport := &http.Transport{
		DialContext: func(ctx context.Context, _, _ string) (net.Conn, error) {
			return (&net.Dialer{Timeout: 4 * time.Second}).DialContext(ctx, "unix", path)
		},
		DisableKeepAlives: true, ResponseHeaderTimeout: 90 * time.Second,
	}
	client := &http.Client{Transport: transport, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	check, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	req, err := http.NewRequestWithContext(check, "GET", local+"status", nil)
	if err != nil {
		return err
	}
	resp, err := client.Do(req)
	if err != nil {
		return err
	}
	const limit = 4 << 20
	b, e := io.ReadAll(io.LimitReader(resp.Body, limit+1))
	resp.Body.Close()
	if e != nil || resp.StatusCode != 200 || len(b) > limit || !eligible(b, q) {
		return errors.New("recipient unavailable")
	}
	// File-put checks the stable node ID against current FileTargets in tailscaled.
	// Chunked transport keeps the final frame authoritative even for known sizes.
	body := &stream{r: r, size: q.Size}
	req, err = http.NewRequestWithContext(ctx, "PUT", local+"file-put/"+url.PathEscape(q.PeerID)+"/"+url.PathEscape(q.Name), body)
	if err != nil {
		return err
	}
	resp, err = client.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 || !body.complete.Load() {
		return errors.New("transfer not accepted")
	}
	return nil
}
