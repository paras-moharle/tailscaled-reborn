package update

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func contract(from string) *Qualification {
	q := &Qualification{Bundle: Bundle, Channel: "stable", Source: strings.Repeat("a", 40), Reborn: strings.Repeat("b", 40), Evidence: digest([]byte("fixture")), Patch: 1}
	if from != "" {
		q.From = []string{from}
		q.Patch = 2
	}
	return q
}
func qualify(t *testing.T, s store, j *journal) {
	t.Helper()
	t.Setenv("TS_MOD_DIR", s.dir)
	must(t, atomic(filepath.Join(s.dir, "module.prop"), []byte("id=paras-tailscaled\nversionCode=02000000\n"), 0600))
	must(t, os.Link(s.path(j.Active), s.bin("reborn-controller")))
	must(t, atomic(s.bin("controller.sha256"), []byte(j.Active), 0600))
	j.Current = identity{j.Active, "1.104.7", 42, contract("")}
	must(t, s.save(*j))
}
func qualifiedFeed(t *testing.T, f *fixture, s store, j *journal) {
	qualify(t, s, j)
	var err error
	f.repo, err = encodeQualified(RoleSigners{f.keys[5], f.keys[4], f.keys[3]}, 2, Policy{"1.104.7", 44, "android-arm64", "reborn-v1", "tailscaled-reborn", 1}, time.Now().Add(time.Hour), bytes.Repeat([]byte("x"), 100), contract(j.Active))
	must(t, err)
}
func TestContract(t *testing.T) {
	old := identity{digest([]byte("a")), "1.104.7", 42, contract("")}
	next := identity{digest([]byte("b")), "1.104.7", 43, contract(old.Digest)}
	if !old.permits(next) {
		t.Fatal("qualified rebuild")
	}
	for _, bad := range []func(*identity){
		func(i *identity) { i.Contract = nil }, func(i *identity) { i.Contract.From = nil },
		func(i *identity) { i.Contract.From = []string{i.Digest} },
		func(i *identity) { i.Contract.From = append(i.Contract.From, old.Digest) },
		func(i *identity) { i.Contract.Patch = 1 }, func(i *identity) { i.Contract.Source = strings.Repeat("c", 40) },
		func(i *identity) { i.Contract.Bundle += "other" }, func(i *identity) { i.Contract.Channel = "canary" },
		func(i *identity) { i.Upstream = "1.104.6" }, func(i *identity) { i.Revision = 42 },
		func(i *identity) { i.Contract.Evidence = "invalid" }, func(i *identity) { i.Contract.Reborn = "" }} {
		trial := next
		trial.Contract = contract(old.Digest)
		bad(&trial)
		if old.permits(trial) {
			t.Fatal("invalid transition accepted")
		}
	}
	next.Upstream = "1.104.8"
	next.Contract.Patch = 1
	if !old.permits(next) {
		t.Fatal("qualified version")
	}
	j := journal{Active: next.Digest, Previous: old.Digest, Current: next, Fallback: old, RollbackState: digest(nil)}
	if _, err := j.transition(old.Digest, true); err != nil {
		t.Fatal(err)
	}
	j.Current.Contract.From = nil
	if _, err := j.transition(old.Digest, true); err == nil {
		t.Fatal("unsafe reverse edge")
	}
}

func TestHistoricalAndUnqualified(t *testing.T) {
	s, j, _ := fixtureStore(t)
	f := newFixture(t)
	must(t, atomic(s.bin("root.json"), signed(t, f.root, f.keys[:2]...), 0600))
	f.publish(t, 2, Policy{"1.104.7", 44, "android-arm64", "reborn-v1", "tailscaled-reborn", 1}, time.Now().Add(time.Hour), bytes.Repeat([]byte("x"), 100))
	if !errors.Is(s.run(context.Background(), "check", f.read), upgradeRequired) {
		t.Fatal("legacy bootstrap")
	}
	qualify(t, s, &j)
	for _, op := range []string{"check", "run"} {
		if !errors.Is(s.run(context.Background(), op, f.read), incompatible) {
			t.Fatal("unqualified feed", op)
		}
	}
	must(t, verify(s.live(), j.Active))
	must(t, atomic(filepath.Join(s.dir, "module.prop"), []byte("id=paras-tailscaled\nversionCode=3"), 0600))
	if s.module() == nil {
		t.Fatal("wrong module")
	}
	var old Policy
	raw, _ := json.Marshal(manifest{Policy{}, contract("")})
	decoder := json.NewDecoder(bytes.NewReader(raw))
	decoder.DisallowUnknownFields()
	if decoder.Decode(&old) == nil {
		t.Fatal("strict legacy decoder must reject new fields")
	}
}

func TestProtectedState(t *testing.T) {
	s := store{dir: t.TempDir()}
	path := filepath.Join(s.dir, "tailscaled.state")
	for _, bad := range []string{`{"_machinekey":"IQ=="}`, "", "null", "{", "{}", `{"_profiles":"e30=","_current-profile":"YQ=="}`, `{"_profiles":"IQ=="}`} {
		must(t, atomic(path, []byte(bad), 0600))
		if _, err := s.fingerprint(); err == nil {
			t.Fatal("invalid store accepted")
		}
	}
	must(t, atomic(path, []byte(syntheticState), 0600))
	stamp, e := s.fingerprint()
	must(t, e)
	if !s.unchanged(stamp) {
		t.Fatal("valid store")
	}
	must(t, os.Chmod(path, 0644))
	if s.unchanged(stamp) {
		t.Fatal("exposed file")
	}
	must(t, atomic(path, []byte(syntheticState+" "), 0600))
	if s.unchanged(stamp) {
		t.Fatal("state changed")
	}
}

var syntheticState = `{"_machinekey":"` + base64.StdEncoding.EncodeToString([]byte("privkey:"+strings.Repeat("1", 64))) + `","_profiles":"eyJhYSI6eyJJRCI6ImFhIiwiS2V5IjoicHJvZmlsZS1hYSJ9fQ==","_current-profile":"cHJvZmlsZS1hYQ==","profile-aa":"eyJXYW50UnVubmluZyI6dHJ1ZX0="}`

func BenchmarkTransition(b *testing.B) {
	old := identity{digest([]byte("a")), "1.104.7", 42, contract("")}
	next := identity{digest([]byte("b")), "1.104.7", 43, contract(old.Digest)}
	for b.Loop() {
		if !old.permits(next) {
			b.Fatal("transition")
		}
	}
}

func TestPendingRecoveryContract(t *testing.T) {
	for _, mode := range []string{"forward", "reverse", "changed", "missing", "wrong-edge", "busy", "failed-stop"} {
		t.Run(mode, func(t *testing.T) {
			s, j, id := fixtureStore(t)
			qualify(t, s, &j)
			j.Trust = Floor{Digest: id, Upstream: "1.104.7", Revision: 43, Qualification: contract(j.Active)}
			stamp, e := s.fingerprint()
			must(t, e)
			j.PendingState = stamp
			script := "#!/bin/sh\n[ \"$1\" = update-quiesce ] && [ /proc/self/fd/3 -ef \"${0%/*}/../lifecycle.lock\" ]\n"
			switch mode {
			case "reverse":
				id = j.Previous
				j.Current.Contract = contract(id)
				j.Fallback = identity{id, "1.104.7", 41, contract("")}
				j.RollbackState = stamp
			case "changed":
				j.PendingState = digest([]byte("other state"))
			case "missing":
				j.Current = identity{}
			case "wrong-edge":
				j.Trust.Qualification.From = []string{j.Previous}
			case "failed-stop":
				script = "#!/bin/sh\nexit 1\n"
			case "busy":
				f, e := lock(filepath.Join(s.dir, "transfer.lock"))
				must(t, e)
				defer f.Close()
			}
			must(t, os.Mkdir(filepath.Join(s.dir, "scripts"), 0700))
			must(t, atomic(filepath.Join(s.dir, "scripts", "tailscaled.service"), []byte(script), 0700))
			j.Pending = id
			must(t, s.save(j))
			must(t, s.selectGeneration(id))
			err := s.run(t.Context(), "recover", nil)
			got, e := s.load()
			must(t, e)
			must(t, verify(s.path(j.Active), j.Active))
			must(t, verify(s.path(id), id))
			if mode == "forward" || mode == "reverse" {
				must(t, err)
				if got.Pending != "" || got.Active != j.Active || (mode == "forward" && got.Quarantine != id) {
					t.Fatal("failed recovery")
				}
				must(t, s.run(t.Context(), "recover", nil))
				must(t, verify(s.live(), j.Active))
			} else {
				if err == nil || got.Pending != id || got.Active != j.Active {
					t.Fatal("lost pending transaction")
				}
				must(t, verify(s.live(), id))
			}
		})
	}
}

func BenchmarkRecovery(b *testing.B) {
	s := store{dir: b.TempDir()}
	check := func(e error) {
		if e != nil {
			b.Fatal(e)
		}
	}
	check(os.Mkdir(s.bin(""), 0700))
	check(s.prepare())
	a, c := []byte("healthy"), []byte("candidate")
	j := journal{Active: digest(a), Pending: digest(c)}
	check(s.stage(j.Active, a))
	check(s.stage(j.Pending, c))
	for b.Loop() {
		b.StopTimer()
		check(s.selectGeneration(j.Pending))
		check(s.save(j))
		b.StartTimer()
		check(s.recover(j, nil))
	}
}
