package update

import (
	"bytes"
	"context"
	"errors"
	"io"
	"os"
	"path/filepath"
	"testing"
	"time"
)

func TestControlFence(t *testing.T) {
	s, j, _ := fixtureStore(t)
	g, e := lock(filepath.Join(s.dir, "update.lock"))
	must(t, e)
	o, e := s.begin(true)
	must(t, e)
	if s.stopUpdate(j.Active) == nil {
		t.Fatal("stale token")
	}
	must(t, s.stopUpdate(o.ID))
	if !errors.Is(o.seal(), cancelled) {
		t.Fatal("activation after cancel")
	}
	must(t, o.finish("cancelled"))
	v, e := s.begin(true)
	must(t, e)
	must(t, v.seal())
	if s.stopUpdate(v.ID) == nil {
		t.Fatal("cancelled after seal")
	}
	g.Close()
	if s.observeProgress().Phase != "interrupted" {
		t.Fatal("abandoned operation")
	}
	for range 25 {
		must(t, v.finish("interrupted"))
	}
	if len(s.history()) != 20 {
		t.Fatal("history not bounded")
	}
	f, e := os.Stat(filepath.Join(s.dir, "update-history.json"))
	must(t, e)
	if f.Mode().Perm() != 0600 {
		t.Fatal("public history")
	}
	must(t, verify(s.live(), j.Active))
}
func TestWireBytes(t *testing.T) {
	s, _, _ := fixtureStore(t)
	o, e := s.begin(true)
	must(t, e)
	ctx := context.WithValue(context.Background(), monitorKey{}, o)
	buf := make([]byte, 123456)
	o.Total = int64(len(buf))
	for _, n := range []int64{o.Total - 1, o.Total + 1, 0, maxBinary + 1} {
		if _, e = engineBody(ctx, bytes.NewReader(buf), n); e == nil {
			t.Fatal(n)
		}
	}
	b, e := engineBody(ctx, bytes.NewReader(buf), o.Total)
	must(t, e)
	if !bytes.Equal(b, buf) || s.snapshot().Received != o.Total {
		t.Fatal("progress")
	}
}
func TestCancelBlockedRequest(t *testing.T) {
	s, j, _ := fixtureStore(t)
	f := newFixture(t)
	must(t, atomic(s.bin("root.json"), signed(t, f.root, f.keys[:2]...), 0600))
	qualifiedFeed(t, f, s, &j)
	started := make(chan bool, 1)
	done := make(chan error, 1)
	ctx, stop := context.WithTimeout(context.Background(), 3*time.Second)
	defer stop()
	go func() {
		done <- s.run(ctx, "run", func(c context.Context, _ string, _ int64) ([]byte, error) {
			started <- true
			<-c.Done()
			return nil, offline
		})
	}()
	select {
	case <-started:
	case <-ctx.Done():
		t.Fatal("not started")
	}
	must(t, s.stopUpdate(s.snapshot().ID))
	if !errors.Is(<-done, cancelled) || s.history()[0].Result != "cancelled" {
		t.Fatal("missed cancel")
	}
	must(t, verify(s.live(), j.Active))
}
func BenchmarkBody(b *testing.B) {
	data := make([]byte, 8<<20)
	for name, f := range map[string]func(io.Reader, int64) ([]byte, error){"before": bounded, "after": func(r io.Reader, n int64) ([]byte, error) { return engineBody(context.Background(), r, n) }} {
		b.Run(name, func(b *testing.B) {
			b.ReportAllocs()
			for range b.N {
				_, e := f(bytes.NewReader(data), int64(len(data)))
				if e != nil {
					b.Fatal(e)
				}
			}
		})
	}
}

func TestPartialOwnership(t *testing.T) {
	s, j, _ := fixtureStore(t)
	unrelated := s.path(".reborn-1234")
	must(t, os.WriteFile(unrelated, []byte("keep"), 0600))
	f, e := os.CreateTemp(s.path(""), ".reborn-")
	must(t, e)
	must(t, s.trackPartial(f))
	_, e = f.WriteString("incomplete")
	must(t, e)
	must(t, f.Close())
	must(t, s.cleanupPartial())
	if _, e = os.Lstat(f.Name()); !errors.Is(e, os.ErrNotExist) {
		t.Fatal("partial retained")
	}
	if b, e := os.ReadFile(unrelated); e != nil || string(b) != "keep" {
		t.Fatal("unrelated file")
	}
	f, e = os.CreateTemp(s.path(""), ".reborn-")
	must(t, e)
	must(t, s.trackPartial(f))
	must(t, f.Close())
	must(t, os.Remove(f.Name()))
	must(t, os.Symlink(s.live(), f.Name()))
	if s.cleanupPartial() == nil {
		t.Fatal("symlink substituted")
	}
	must(t, verify(s.live(), j.Active))
}
func TestDeferralAndRestart(t *testing.T) {
	s, j, _ := fixtureStore(t)
	for _, what := range []string{"lifecycle", "transfer"} {
		l, e := lock(filepath.Join(s.dir, what+".lock"))
		must(t, e)
		if s.preflight() == nil {
			t.Fatal("contention", what)
		}
		must(t, l.Close())
		must(t, s.preflight())
	}
	a := activity{Attempt: 123456, Result: "offline", Failures: 4}
	must(t, s.record(a))
	p := schedule{"automatic", 24}
	at := p.next((store{dir: s.dir}).activity())
	if at-a.Attempt <= 86400 || at-a.Attempt > 86400+11700 || p.due(a, at-1) || !p.due(a, at) {
		t.Fatal("backoff", at)
	}
	if (schedule{"manual", 24}).due(a, at) {
		t.Fatal("manual dispatch")
	}
	if failure(s.space(1<<60)) != "storage" || failure(os.ErrPermission) != "permission" {
		t.Fatal("failure classification")
	}
	must(t, verify(s.live(), j.Active))
}
func BenchmarkScheduleIdle(b *testing.B) {
	s := store{dir: b.TempDir()}
	if e := s.record(activity{Attempt: time.Now().Unix()}); e != nil {
		b.Fatal(e)
	}
	b.Setenv("TS_UPDATE_AUTO", "true")
	for b.Loop() {
		if e := s.run(b.Context(), "scheduled", nil); e != nil {
			b.Fatal(e)
		}
	}
}
func BenchmarkSignedMetadata(b *testing.B) {
	f := newFixture(b)
	root := signed(b, f.root, f.keys[:2]...)
	prior := Floor{Root: root}
	f.publish(b, 1, Policy{"1.104.7", 1, "android-arm64", "reborn-v1", "tailscaled-reborn", 1}, time.Now().Add(time.Hour), make([]byte, 256))
	c, e := refresh(b.Context(), f.read, prior)
	must(b, e)
	for label, base := range map[string]Floor{"seed": prior, "known": c.Floor} {
		b.Run(label, func(b *testing.B) {
			for b.Loop() {
				_, err := refresh(b.Context(), f.read, base)
				if err != nil {
					b.Fatal(err)
				}
			}
		})
	}
}
func BenchmarkVerifyEngine(b *testing.B) {
	path := os.Getenv("REBORN_TEST_ENGINE")
	if path == "" {
		b.Skip("set engine path")
	}
	data, e := os.ReadFile(path)
	must(b, e)
	id := digest(data)
	b.SetBytes(int64(len(data)))
	for b.Loop() {
		if err := verify(path, id); err != nil {
			b.Fatal(err)
		}
	}
}
