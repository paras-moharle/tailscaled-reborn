package update

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"os"
	"path/filepath"
	"time"
)

// update.lock serializes writers. control.lock only fences a cancellation
// request against the last reversible transition; never wait for update.lock.
type progress struct {
	ID, Phase, Version                    string
	Patch, Received, Total, Started, Rate int64
	Cancelable, Active                    bool
}
type operation struct {
	store
	progress
	last time.Time
}
type monitorKey struct{}

var cancelled = errors.New("cancelled")
var paused = errors.New("daemon stopped")
var expired = errors.New("expired metadata")
var pending = errors.New("pending recovery")
var settling = errors.New("daemon not settled")

func (s store) snapshot() progress {
	var p progress
	if b, e := readPrivate(filepath.Join(s.dir, "update-progress.json"), 1024); e == nil && json.Unmarshal(b, &p) == nil && valid(p.ID) {
		return p
	}
	return progress{}
}
func (s store) observeProgress() progress {
	p := s.snapshot()
	if p.Active {
		if l, e := lock(filepath.Join(s.dir, "update.lock")); e == nil {
			defer l.Close()
			p = s.snapshot()
			if p.Active {
				p.Active = false
				p.Cancelable = false
				p.Phase = "interrupted"
			}
		}
	}
	return p
}
func (s store) stopUpdate(id string) error {
	if !valid(id) {
		return rejected
	}
	l, e := lock(filepath.Join(s.dir, "control.lock"))
	if e != nil {
		return e
	}
	defer l.Close()
	p := s.observeProgress()
	if !p.Active || !p.Cancelable || p.ID != id {
		return rejected
	}
	return atomic(filepath.Join(s.dir, "update-stop"), []byte(id), 0600)
}
func (o *operation) stopped() bool {
	b, e := readPrivate(filepath.Join(o.dir, "update-stop"), 64)
	return e == nil && string(b) == o.ID
}
func (o *operation) publish() error {
	b, e := json.Marshal(o.progress)
	if e != nil {
		return e
	}
	return atomic(filepath.Join(o.dir, "update-progress.json"), b, 0600)
}
func (o *operation) phase(name string) error {
	if o.Cancelable && o.stopped() {
		return cancelled
	}
	o.Phase = name
	return o.publish()
}
func (o *operation) seal() error {
	l, e := lock(filepath.Join(o.dir, "control.lock"))
	if e != nil {
		return e
	}
	defer l.Close()
	if o.stopped() {
		return cancelled
	}
	o.Cancelable = false
	return o.phase("activating")
}
func (s store) begin(allowCancel bool) (*operation, error) {
	var token [32]byte
	if _, e := rand.Read(token[:]); e != nil {
		return nil, e
	}
	o := &operation{store: s, progress: progress{ID: hex.EncodeToString(token[:]), Active: true, Cancelable: allowCancel, Started: time.Now().Unix()}}
	return o, o.phase("checking")
}

type event struct {
	At      int64
	Version string
	Patch   int64
	Result  string
}

func (s store) history() []event {
	var h []event
	if b, e := readPrivate(filepath.Join(s.dir, "update-history.json"), 8192); e != nil || json.Unmarshal(b, &h) != nil || len(h) > 20 {
		return []event{}
	}
	return h
}
func (o *operation) finish(result string) error {
	o.Active = false
	o.Cancelable = false
	if e := o.phase(result); e != nil {
		return e
	}
	h := append([]event{{time.Now().Unix(), o.Version, o.Patch, result}}, o.history()...)
	if len(h) > 20 {
		h = h[:20]
	}
	b, e := json.Marshal(h)
	if e != nil {
		return e
	}
	return atomic(filepath.Join(o.dir, "update-history.json"), b, 0600)
}

// Only network I/O is asynchronously cancellable. No permanent watcher.
func (o *operation) fetch(ctx context.Context, src source) source {
	return func(_ context.Context, name string, n int64) ([]byte, error) {
		c, stop := context.WithCancel(context.WithValue(ctx, monitorKey{}, o))
		defer stop()
		go func() {
			t := time.NewTicker(500 * time.Millisecond)
			defer t.Stop()
			for {
				select {
				case <-c.Done():
					return
				case <-t.C:
					if o.stopped() {
						stop()
						return
					}
				}
			}
		}()
		b, e := src(c, name, n)
		if o.stopped() {
			return nil, cancelled
		}
		return b, e
	}
}

// Allocate the signed length exactly once. Never reuse unauthenticated partial bytes.
func engineBody(ctx context.Context, r io.Reader, n int64) ([]byte, error) {
	if n <= 0 || n > maxBinary {
		return nil, rejected
	}
	o, _ := ctx.Value(monitorKey{}).(*operation)
	b := make([]byte, n)
	start := time.Now()
	for at := 0; at < len(b); {
		if e := ctx.Err(); e != nil {
			return nil, e
		}
		end := at + 65536
		if end > len(b) {
			end = len(b)
		}
		if _, e := io.ReadFull(r, b[at:end]); e != nil {
			return nil, offline
		}
		at = end
		if o != nil && (at == len(b) || time.Since(o.last) >= time.Second) {
			o.Received = int64(at)
			if d := time.Since(start); d >= 2*time.Second {
				o.Rate = int64(float64(at) / d.Seconds())
			}
			if e := o.phase("downloading"); e != nil {
				return nil, e
			}
			o.last = time.Now()
		}
	}
	var extra [1]byte
	if count, e := io.ReadFull(r, extra[:]); count != 0 || e != io.EOF {
		return nil, rejected
	}
	return b, nil
}

func describe(i identity) map[string]any {
	if !i.matches(i.Digest) {
		return nil
	}
	return map[string]any{"version": i.Upstream, "patch": i.Contract.Patch, "channel": i.Contract.Channel, "revision": i.Revision, "digest": i.Digest, "arch": "arm64"}
}
func (s store) inspection(j journal, p schedule, previous string, moduleOK bool) error {
	a := s.activity()
	last := s.snapshot()
	if last.Phase == "restored-awaiting-start" {
		a.Result = last.Phase
	}
	if last.Active {
		last.Active = false
		last.Cancelable = false
		last.Phase = "interrupted"
		a.Result = "interrupted"
	}
	view := map[string]any{"ok": true, "contract": 1, "active": j.Active, "rollback": previous, "trusted": moduleOK && len(j.Trust.Root) > 0 && j.Current.matches(j.Active), "activeRevision": j.Current.Revision, "activeUpstream": j.Current.Upstream, "policy": p, "last": a, "revision": j.Trust.Revision, "verifiedTarget": j.Trust.Digest, "installed": describe(j.Current), "previous": describe(j.Fallback), "cached": describe(j.Trust.identity()), "bytes": j.Trust.Bytes, "history": s.history(), "next": p.next(a), "progress": last, "moduleCompatible": moduleOK}
	if moduleOK {
		view["moduleCode"] = "02000000"
	}
	if !s.allowed() {
		view["paused"] = true
	} else if lk, e := lock(filepath.Join(s.dir, "lifecycle.lock")); e == nil {
		defer lk.Close()
		if h, e := s.status(); e == nil && h.reports(j.Current.Upstream) && s.service(lk, "update-owned") == nil {
			view["running"] = describe(j.Current)
		}
	}
	return json.NewEncoder(os.Stdout).Encode(view)
}

func (s store) preflight() error {
	l, e := lock(filepath.Join(s.dir, "lifecycle.lock"))
	if e != nil {
		return e
	}
	defer l.Close()
	t, e := lock(filepath.Join(s.dir, "transfer.lock"))
	if e != nil {
		return transferBusy
	}
	return t.Close()
}
