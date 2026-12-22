package bridge

import (
	"context"
	"crypto/sha256"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"

	"golang.org/x/sys/unix"
)

// A crash between rename and acknowledgement cannot be resolved from a
// filename. Leave a durable hold for review rather than publishing twice.
type receiptGuard struct {
	scope, folder string
	path          string
	uncertain     bool
}

func receipt(path, scope, name string) *receiptGuard {
	return &receiptGuard{scope: scope, path: filepath.Join(filepath.Dir(path), fmt.Sprintf(".receipt-%x", sha256.Sum256([]byte(scope+"\x00"+name))))}
}
func (g *receiptGuard) sync() error {
	d, e := os.Open(filepath.Dir(g.path))
	if e != nil {
		return e
	}
	defer d.Close()
	return d.Sync()
}
func (g *receiptGuard) arm() error {
	f, e := os.OpenFile(g.path, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
	if e != nil {
		return e
	}
	if e = f.Close(); e == nil {
		e = g.sync()
	}
	if e != nil {
		g.finish()
	}
	return e
}
func (g *receiptGuard) finish() {
	if !g.uncertain && os.Remove(g.path) == nil {
		_ = g.sync()
	}
}

type waiting struct {
	Name string
	Size *int64
}

func receiptAccount(path string) string {
	var s Snapshot
	if readLocal(path, "status?peers=false", &s) != nil || s.BackendState != "Running" || s.Self == nil || s.Self.ID == "" || s.Self.UserID <= 0 {
		return ""
	}
	return fmt.Sprintf("%s/%d", s.Self.ID, s.Self.UserID)
}

// Called under transfer (shared) then receive-sweep (exclusive). Use the
// daemon's completed-file list and exact HTTP length, never CLI scratch files.
func collectWaiting(path, dst, wait string, out io.Writer) error {
	seconds, e := strconv.Atoi(wait)
	if e != nil || seconds < 0 || seconds > 9999 {
		return errUnsafe
	}
	var files []waiting
	if seconds > 0 {
		client := socketClient(path)
		client.Timeout = time.Duration(seconds+4) * time.Second
		res, err := client.Get(local + "files/?waitsec=" + wait)
		if err != nil {
			return err
		}
		res.Body.Close()
		if res.StatusCode != 200 {
			return errUnsafe
		}
	}
	if readLocal(path, "files/", &files) != nil {
		return errUnsafe
	}
	if len(files) == 0 {
		return nil
	}
	account := receiptAccount(path)
	if account == "" {
		return errUnsafe
	}
	b, e := directory(dst)
	if e != nil {
		return e
	}
	defer unix.Close(b)
	var failed error
	for _, f := range files {
		if !basenameOK(f.Name) || strings.HasSuffix(f.Name, ".partial") || strings.HasSuffix(f.Name, ".deleted") || f.Size == nil || *f.Size < 0 {
			failed = errUnsafe
			continue
		}
		name, err := collectFile(path, account, dst, b, f.Name, *f.Size, 60*time.Second)
		if err != nil {
			failed = err
			continue
		}
		if _, e = fmt.Fprintln(out, name); e != nil {
			return e
		}
	}
	return failed
}

// Each blocking socket read gets its own idle budget. Local publication
// and fsync time do not consume the next read's budget.
type receiptConn struct {
	net.Conn
	idle time.Duration
}

func (c receiptConn) Read(p []byte) (int, error) {
	if err := c.SetReadDeadline(time.Now().Add(c.idle)); err != nil {
		return 0, err
	}
	return c.Conn.Read(p)
}
func collectFile(path, account, dst string, b int, name string, size int64, timeout time.Duration) (string, error) {
	guard := receipt(path, account, name)
	guard.folder = dst
	if _, err := os.Lstat(guard.path); !os.IsNotExist(err) {
		return "", errUnsafe
	}
	endpoint := local + "files/" + url.PathEscape(name)
	client := socketClient(path)
	client.Timeout = 0
	transport := client.Transport.(*http.Transport)
	transport.ResponseHeaderTimeout = timeout
	dial := transport.DialContext
	transport.DialContext = func(ctx context.Context, network, addr string) (net.Conn, error) {
		ctx, cancel := context.WithTimeout(ctx, timeout)
		defer cancel()
		conn, e := dial(ctx, network, addr)
		if e != nil {
			return nil, e
		}
		return receiptConn{conn, timeout}, nil
	}
	res, e := client.Get(endpoint)
	if e != nil {
		return "", e
	}
	defer res.Body.Close()
	if res.StatusCode != 200 || res.ContentLength != size {
		return "", errUnsafe
	}
	return publishStream(b, name, res.Body, size, io.Copy, func() bool { return receiptAccount(path) == account }, func() error {
		ctx, cancel := context.WithTimeout(context.Background(), 4*time.Second)
		defer cancel()
		req, e := http.NewRequestWithContext(ctx, http.MethodDelete, endpoint, nil)
		if e != nil {
			return e
		}
		reply, e := client.Do(req)
		if e != nil {
			return e
		}
		defer reply.Body.Close()
		if reply.StatusCode != 204 {
			return errUnsafe
		}
		return nil
	}, guard)
}
