package update

import (
	"errors"
	"os"
	"path/filepath"
	"testing"
)

func fixtureStore(t *testing.T) (store, journal, string) {
	t.Helper()
	s := store{dir: t.TempDir()}
	must(t, os.Mkdir(filepath.Join(s.dir, "bin"), 0755))
	must(t, s.prepare())
	for _, n := range []string{"tailscaled.state", "taildrop.dir", "inbox-sentinel"} {
		p := filepath.Join(s.dir, n)
		if n == "tailscaled.state" {
			n = syntheticState
		}
		must(t, os.WriteFile(p, []byte(n), 0600))
		t.Cleanup(func() {
			if b, e := os.ReadFile(p); e != nil || string(b) != n {
				t.Error("unrelated state changed")
			}
		})
	}
	a, b, old := []byte("healthy"), []byte("candidate"), []byte("prior")
	j := journal{Active: digest(a), Previous: digest(old), Trust: Floor{Revision: 42}}
	for _, data := range [][]byte{a, b, old} {
		must(t, s.stage(digest(data), data))
	}
	must(t, s.selectGeneration(j.Active))
	must(t, s.save(j))
	return s, j, digest(b)
}
func TestBoundaries(t *testing.T) {
	for _, point := range []string{"prepared", "quiescing", "switched", "probed", "committed"} {
		t.Run(point, func(t *testing.T) {
			s, j, b := fixtureStore(t)
			stop := errors.New("interrupted")
			s.boundary = func(at string) error {
				if at == point {
					return stop
				}
				return nil
			}
			if !errors.Is(s.activate(j, b, func(id string) error { return verify(s.live(), id) }), stop) {
				t.Fatal("wrong boundary")
			}
			restart := store{dir: s.dir}
			state, e := restart.load()
			must(t, e)
			must(t, restart.recover(state, nil))
			state, e = restart.load()
			must(t, e)
			must(t, restart.recover(state, nil))
			if point == "committed" {
				if state.Active != b || state.Previous != j.Active {
					t.Fatal("commit lost")
				}
			} else if point == "prepared" || point == "quiescing" {
				if state.Active != j.Active || state.Quarantine != "" || state.Phase != "" {
					t.Fatal("unused engine quarantined")
				}
			} else if state.Active != j.Active || state.Previous != j.Previous || state.Quarantine != b {
				t.Fatal("recovery lost fallback")
			}
			if state.Pending != "" || state.Trust.Revision != 42 {
				t.Fatal("journal lost")
			}
		})
	}
}
func TestBadProbeAndRollback(t *testing.T) {
	s, j, b := fixtureStore(t)
	bad := func(string) error { return rejected }
	if s.activate(j, b, bad) == nil {
		t.Fatal("failed probe committed")
	}
	p, e := s.load()
	must(t, e)
	if p.Pending != b {
		t.Fatal("failed recovery hidden")
	}
	must(t, s.recover(p, nil))
	p, e = s.load()
	must(t, e)
	if p.Quarantine != b || p.Active != j.Active {
		t.Fatal("bad fallback")
	}
	if s.activate(p, b, func(string) error { return nil }) == nil {
		t.Fatal("retry loop")
	}
	must(t, s.activate(p, j.Previous, func(id string) error { return verify(s.live(), id) }))
	must(t, verify(s.live(), j.Previous))
}
func TestBusyCorruptionAndLinks(t *testing.T) {
	s, j, b := fixtureStore(t)
	path := s.path("lock")
	l, e := lock(path)
	must(t, e)
	defer l.Close()
	if _, e = lock(path); e == nil {
		t.Fatal("concurrent writer")
	}
	must(t, os.Remove(s.path(b)))
	must(t, os.Symlink(s.live(), s.path(b)))
	if s.stage(b, []byte("candidate")) == nil {
		t.Fatal("followed symlink")
	}
	must(t, os.Remove(s.path(b)))
	must(t, os.WriteFile(s.path(b), []byte("wrong"), 0700))
	if s.activate(j, b, func(string) error { t.Fatal("invoked unverified candidate"); return nil }) == nil {
		t.Fatal("corruption accepted")
	}
	must(t, verify(s.live(), j.Active))
}

func TestHealth(t *testing.T) {
	kernel, user := true, false
	h := health{BackendState: "Running", TUN: &kernel, Self: &struct {
		ID     string
		UserID int64
	}{"test", 1}}
	if !h.compatible(h) {
		t.Fatal("healthy rejected")
	}
	for _, bad := range []health{{BackendState: "NeedsLogin"}, {BackendState: "Running", TUN: &user, Self: h.Self}, {BackendState: "Running", TUN: &kernel}} {
		if h.compatible(bad) {
			t.Fatal("identity or mode change accepted")
		}
	}
	loggedOut := health{BackendState: "NeedsLogin"}
	if !loggedOut.compatible(loggedOut) {
		t.Fatal("logged-out state lost")
	}
}

func TestRetirement(t *testing.T) {
	s, j, next := fixtureStore(t)
	unknown := []byte("not tracked")
	must(t, s.stage(digest(unknown), unknown))
	interrupted := errors.New("interrupt")
	s.boundary = func(point string) error {
		if point == "committed" {
			return interrupted
		}
		return nil
	}
	if !errors.Is(s.activate(j, next, func(id string) error { return verify(s.live(), id) }), interrupted) {
		t.Fatal("no interruption")
	}
	state, e := s.load()
	must(t, e)
	if len(state.Retired) != 1 || state.Retired[0] != j.Previous {
		t.Fatal("unrecorded retirement")
	}
	must(t, verify(s.path(j.Previous), j.Previous))
	state.Pending = digest(unknown)
	s.collect(state)
	must(t, verify(s.path(j.Previous), j.Previous))
	state.Pending = ""
	state.retire(state.Active)
	state.retire(state.Previous)
	s.collect(state)
	if _, err := os.Lstat(s.path(j.Previous)); !errors.Is(err, os.ErrNotExist) {
		t.Fatal("retired file retained")
	}
	loaded, err := s.load()
	must(t, err)
	if len(loaded.Retired) != 0 {
		t.Fatal("journal not compacted")
	}
	for _, id := range []string{next, j.Active, digest(unknown)} {
		must(t, verify(s.path(id), id))
	}
	s.collect(loaded)
}

func TestRetentionFailure(t *testing.T) {
	s, j, _ := fixtureStore(t)
	id := digest([]byte("untrusted"))
	must(t, os.Symlink(filepath.Join(s.dir, "tailscaled.state"), s.path(id)))
	j.retire(id)
	s.collect(j)
	if _, e := os.Readlink(s.path(id)); e != nil {
		t.Fatal("link removed")
	}
}

func TestRunningEngineVersion(t *testing.T) {
	for _, v := range []string{"1.104.7", "1.104.7-tcbc74fe48"} {
		if !(health{Version: v}).reports("1.104.7") {
			t.Fatal(v)
		}
	}
	for _, v := range []string{"", "1.104.70", "1.98.7", "1.104.7extra"} {
		if (health{Version: v}).reports("1.104.7") {
			t.Fatal(v)
		}
	}
}

func TestAbortOnlyBeforeSelection(t *testing.T) {
	for _, switched := range []bool{false, true} {
		s, j, b := fixtureStore(t)
		s.beforeSwitch = func(p journal) error {
			if switched {
				must(t, s.selectGeneration(b))
			}
			return stateUnsafe
		}
		if !errors.Is(s.activate(j, b, func(string) error { return nil }), stateUnsafe) {
			t.Fatal("false success")
		}
		got, e := s.load()
		must(t, e)
		if (got.Pending != "") != switched {
			t.Fatal("ambiguous transaction cleared or safe abort stranded")
		}
		if switched && s.recover(got, nil) == nil {
			t.Fatal("wrong live digest")
		}
	}
}

func TestPreparedEnrollmentChange(t *testing.T) {
	for _, phase := range []string{"prepared", "quiescing", "switching", "switched", ""} {
		t.Run("phase-"+phase, func(t *testing.T) {
			s, j, next := fixtureStore(t)
			stamp, err := s.fingerprint()
			must(t, err)
			j.Pending, j.PendingState, j.Phase = next, stamp, phase
			must(t, s.save(j))
			state := filepath.Join(s.dir, "tailscaled.state")
			changed := syntheticState + "\n"
			must(t, os.WriteFile(state, []byte(changed), 0600))
			defer func() { must(t, os.WriteFile(state, []byte(syntheticState), 0600)) }()
			if s.unchanged(stamp) {
				t.Fatal("fixture unchanged")
			}
			s.beforeRestore = s.recoveryGuard(nil)
			e := s.recover(j, nil)
			after, err := s.load()
			must(t, err)
			if phase == "prepared" || phase == "quiescing" {
				must(t, e)
				if after.Pending != "" || after.Active != j.Active {
					t.Fatal("stranded transaction")
				}
				must(t, s.recover(after, nil))
			} else if e == nil || after.Pending != next {
				t.Fatal("ambiguous transition cleared")
			}
			b, err := os.ReadFile(state)
			must(t, err)
			if string(b) != changed {
				t.Fatal("rewrote enrollment")
			}
		})
	}
}

func TestManualAbortGuard(t *testing.T) {
	s, j, next := fixtureStore(t)
	j.Pending = next
	for _, phase := range []string{"", "switched", "switching", "quiescing"} {
		j.Phase = phase
		must(t, s.save(j))
		err := s.run(t.Context(), "recover-prepared", nil)
		if (err == nil) != (phase == "quiescing") {
			t.Fatalf("phase %q err %v", phase, err)
		}
	}
	if s.run(t.Context(), "recover-prepared", nil) == nil {
		t.Fatal("stale recovery accepted")
	}
}
