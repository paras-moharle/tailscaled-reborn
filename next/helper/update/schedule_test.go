package update

import (
	"context"
	"errors"
	"golang.org/x/sys/unix"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestPolicyAndBackoff(t *testing.T) {
	s, j, _ := fixtureStore(t)
	t.Setenv("TS_UPDATE_AUTO", "true")
	t.Setenv("TS_UPDATE_INTERVAL_HOURS", "24")
	p, e := s.preferences()
	must(t, e)
	if p.Mode != "notify" {
		t.Fatal(p)
	}
	t.Setenv("TS_UPDATE_AUTO", "false")
	p, e = s.preferences()
	must(t, e)
	if p.Mode != "manual" {
		t.Fatal(p)
	}
	unreachable := func(context.Context, string, int64) ([]byte, error) { t.Fatal("unexpected request"); return nil, nil }
	must(t, s.run(context.Background(), "scheduled", unreachable))
	for _, b := range []string{`{"mode":"automatic","hours":0}`, `{"mode":"automatic","hours":169}`, `{"mode":"never","hours":24}`, `{"mode":"manual","mode":"automatic","hours":12}`} {
		if s.writePolicy(strings.NewReader(b)) == nil {
			t.Fatal(b)
		}
	}
	if s.writePolicy(strings.NewReader(`{"mode":"notify","hours":12}`)) == nil {
		t.Fatal("short policy accepted")
	}
	must(t, atomic(filepath.Join(s.dir, "update-policy.json"), []byte(`{"mode":"notify","hours":12}`), 0600))
	if got, err := s.preferences(); err != nil || got.Hours != 24 || got.Mode != "notify" {
		t.Fatal("legacy interval")
	}
	f := newFixture(t)
	must(t, atomic(s.bin("root.json"), signed(t, f.root, f.keys[:2]...), 0600))
	qualifiedFeed(t, f, s, &j)
	read := func(c context.Context, n string, l int64) ([]byte, error) {
		if strings.HasPrefix(n, "targets/") {
			t.Fatal("notify downloaded binary")
		}
		return f.read(c, n, l)
	}
	must(t, s.run(context.Background(), "scheduled", read))
	a := s.activity()
	if a.Result != "available" || a.Version != "1.104.7" {
		t.Fatal(a)
	}
	must(t, s.run(context.Background(), "scheduled", unreachable))
	failed := func(context.Context, string, int64) ([]byte, error) { return nil, offline }
	if !errors.Is(s.run(context.Background(), "check", failed), offline) {
		t.Fatal("offline status lost")
	}
	after := s.activity()
	if after.Result != "offline" || after.Verified != a.Verified || after.Version != a.Version {
		t.Fatal(after)
	}
	must(t, s.run(context.Background(), "scheduled", unreachable))
	p, e = s.preferences()
	must(t, e)
	if p.due(after, after.Attempt+86399) || !p.due(after, after.Attempt+86400) {
		t.Fatal("backoff")
	}
	state, e := s.load()
	must(t, e)
	if state.Active != j.Active || state.Trust.Revision != 44 {
		t.Fatal(state.Active)
	}
	must(t, verify(s.live(), j.Active))
	must(t, s.writePolicy(strings.NewReader(`{"mode":"automatic","hours":24}`)))
	guard, e := lock(filepath.Join(s.dir, "update.lock"))
	must(t, e)
	defer guard.Close()
	if s.writePolicy(strings.NewReader(`{"mode":"notify","hours":24}`)) == nil {
		t.Fatal("concurrent change")
	}
	if s.run(context.Background(), "check", unreachable) == nil {
		t.Fatal("concurrent check")
	}
}

func TestStoppedAndTransferBlock(t *testing.T) {
	s, j, _ := fixtureStore(t)
	guard, e := lock(filepath.Join(s.dir, "transfer.lock"))
	must(t, e)
	must(t, unix.Flock(int(guard.Fd()), unix.LOCK_SH|unix.LOCK_NB))
	if !errors.Is(s.run(context.Background(), "rollback", nil), transferBusy) {
		t.Fatal("transfer not deferred")
	}
	j.Pending = j.Previous
	must(t, s.save(j))
	if !errors.Is(s.run(context.Background(), "recover", nil), transferBusy) {
		t.Fatal("pending recovery not deferred")
	}
	j.Pending = ""
	must(t, s.save(j))
	guard.Close()
	must(t, os.Mkdir(filepath.Join(s.dir, "run"), 0700))
	must(t, atomic(filepath.Join(s.dir, "run/daemon.wanted"), []byte("stopped"), 0600))
	if s.run(context.Background(), "rollback", nil) == nil {
		t.Fatal("started paused service")
	}
	must(t, verify(s.live(), j.Active))
}

func TestConcurrentPolicyCompare(t *testing.T) {
	s, _, _ := fixtureStore(t)
	must(t, s.writePolicy(strings.NewReader(`{"mode":"manual","hours":24}`)))
	results := make(chan error, 2)
	for _, mode := range []string{"notify", "automatic"} {
		go func(mode string) {
			results <- s.writePolicy(strings.NewReader(`{"mode":"` + mode + `","hours":48,"expected":{"mode":"manual","hours":24}}`))
		}(mode)
	}
	if (<-results == nil) == (<-results == nil) {
		t.Fatal("expected exactly one writer")
	}
	actual, e := s.preferences()
	if e != nil || actual.Hours != 48 || actual.Mode == "manual" {
		t.Fatal(actual, e)
	}
}
