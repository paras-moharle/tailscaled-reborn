package bridge

import (
	"bufio"
	"context"
	"crypto/rand"
	"crypto/sha256"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
	"time"
)

type createQuery struct {
	Scope, Peer, Path, Action, Name, Folder string
	Size                                    int64
}
type createResult struct {
	State, Path, Digest string
	Bytes               int64
}

func safeLeaf(s string) bool {
	return len(s) > 0 && len(s) <= 160 && strings.Trim(s, " .") == s && !strings.ContainsAny(s, "/:?#") && drivePath("/"+s)
}
func (q createQuery) safe() bool {
	if !drivePath(q.Path) || strings.Count(q.Path, "/") < 3 || q.Peer == "" || q.Scope == "" || !safeLeaf(q.Folder) || len(q.Path)+len(q.Folder)+len(q.Name)+64 > 2048 {
		return false
	}
	for _, part := range strings.Split(q.Path[1:], "/") {
		if !safeLeaf(part) {
			return false
		}
	}
	return q.Action == "folder" && q.Name == "" || q.Action == "upload" && safeLeaf(q.Name) && q.Size >= -1
}

func driveCreate(socket string, in io.Reader, out io.Writer) error {
	r := bufio.NewReaderSize(in, 16384)
	line, e := r.ReadSlice('\n')
	var q createQuery
	if e != nil || json.Unmarshal(line, &q) != nil || !q.safe() {
		return errDrive
	}
	release, e := acquire(socket, "transfer", true)
	if e != nil {
		return e
	}
	defer release()
	stat := driveQuery{Contract: 2, Scope: q.Scope, Peer: q.Peer, Path: q.Path, Action: "stat"}
	valid := func() bool {
		s, p, e := driveState(socket)
		stat.peers = p
		return e == nil && s == q.Scope && stat.authorized(p)
	}
	if !valid() {
		return errDrive
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Hour)
	defer cancel()
	result := createDriveItem(ctx, driveClient(), q, stat, &driveFrames{r: r}, valid, func() bool {
		_, err := fmt.Fprintln(out, "READY")
		if err != nil {
			return false
		}
		_, err = r.Peek(4)
		return err == nil
	})
	return json.NewEncoder(out).Encode(result)
}

func createDriveItem(ctx context.Context, c *http.Client, q createQuery, stat driveQuery, in io.Reader, valid func() bool, ready func() bool) createResult {
	result := createResult{State: "unavailable"}
	directory := func(p string) bool {
		stat.Path = p
		data, e := driveFetch(c, stat)
		var rows []driveItem
		return e == nil && json.Unmarshal(data, &rows) == nil && len(rows) == 1 && rows[0].Directory && rows[0].Path == p && rows[0].Peer == q.Peer
	}
	if !q.safe() || !valid() || !directory(q.Path) || !valid() || ctx.Err() != nil {
		return result
	}
	target := url.URL{Scheme: "http", Host: "100.100.100.100:8080", Path: q.Path + "/" + q.Folder}
	req, _ := http.NewRequestWithContext(ctx, "MKCOL", target.String(), nil)
	result.State = "uncertain"
	res, e := c.Do(req)
	if e != nil {
		return result
	}
	res.Body.Close()
	switch res.StatusCode {
	case 403:
		result.State = "denied"
		return result
	case 405, 409, 412:
		result.State = "conflict"
		return result
	case 201:
	default:
		return result
	}
	if !valid() || !directory(target.Path) || !valid() {
		return result
	}
	result.Path = target.Path
	if q.Action == "folder" {
		result.State = "created"
		return result
	}
	// xnet PUT truncates regardless of If-None-Match. Never accept a file
	// destination from the caller. Only inside a freshly created collection,
	// use a second independent secret name never disclosed before the PUT.
	if !ready() || !valid() || ctx.Err() != nil {
		return result
	}
	var token [24]byte
	rand.Read(token[:])
	target.Path += fmt.Sprintf("/%x-%s", token, q.Name)
	result.Path = target.Path
	stream := *c
	stream.Timeout = 0
	hash := sha256.New()
	body := &driveCountReader{closed: make(chan struct{}), r: io.TeeReader(in, hash)}
	req, _ = http.NewRequestWithContext(ctx, "PUT", target.String(), body)
	req.Header.Set("If-None-Match", "*")
	res, e = stream.Do(req)
	if e != nil {
		return result
	}
	res.Body.Close()
	if res.StatusCode != 201 || !valid() {
		return result
	}
	req, _ = http.NewRequestWithContext(ctx, "GET", target.String(), nil)
	req.Header.Set("Cache-Control", "no-cache")
	res, e = stream.Do(req)
	if e != nil {
		return result
	}
	defer res.Body.Close()
	if res.StatusCode != 200 || res.Header.Get("Content-Encoding") != "" {
		return result
	}
	// Only inspect the request hash after the transport has finished reading.
	select {
	case <-body.closed:
	case <-ctx.Done():
		return result
	}
	if !body.eof || q.Size >= 0 && body.n != q.Size {
		return result
	}
	remote := sha256.New()
	n, e := io.Copy(remote, io.LimitReader(res.Body, body.n+1))
	if e != nil || n != body.n || string(remote.Sum(nil)) != string(hash.Sum(nil)) || !valid() {
		return result
	}
	return createResult{"verified", target.Path, fmt.Sprintf("%x", hash.Sum(nil)), n}
}

type driveCountReader struct {
	r      io.Reader
	n      int64
	eof    bool
	closed chan struct{}
}

func (r *driveCountReader) Read(b []byte) (int, error) {
	n, e := r.r.Read(b)
	r.n += int64(n)
	r.eof = e == io.EOF
	return n, e
}
func (r *driveCountReader) Close() error { close(r.closed); return nil }

// A closed pipe is interruption, never a successful end of an unknown-length upload.
type driveFrames struct {
	header   [4]byte
	r        io.Reader
	left     uint32
	finished bool
}

func (f *driveFrames) Read(p []byte) (int, error) {
	if f.finished {
		return 0, io.EOF
	}
	if f.left == 0 {
		if _, e := io.ReadFull(f.r, f.header[:]); e != nil {
			return 0, io.ErrUnexpectedEOF
		}
		f.left = binary.BigEndian.Uint32(f.header[:])
		if f.left > 65536 {
			return 0, errDrive
		}
		if f.left == 0 {
			f.finished = true
			return 0, io.EOF
		}
	}
	n, e := io.ReadFull(f.r, p[:min(len(p), int(f.left))])
	f.left -= uint32(n)
	if e != nil {
		return n, io.ErrUnexpectedEOF
	}
	return n, nil
}
