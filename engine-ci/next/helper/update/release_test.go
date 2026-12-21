package update

import (
	"context"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestEngineLifecycle(t *testing.T) {
	path := os.Getenv("REBORN_TEST_ENGINE")
	if path == "" {
		t.Skip("requires Android cross-build")
	}
	version := os.Getenv("REBORN_TEST_VERSION")
	if version == "" {
		version = "1.104.7"
	}
	body, e := os.ReadFile(path)
	must(t, e)
	ctx := context.Background()
	f := newFixture(t)
	keys := RoleSigners{f.keys[5], f.keys[4], f.keys[3]}
	root := signed(t, f.root, f.keys[:2]...)
	prior := Floor{Root: root, Revision: 42}
	exp := time.Now().Add(time.Hour)
	wrong := keys
	wrong.Snapshot = keys.Timestamp
	if repo, _, e := BuildRelease(ctx, prior, wrong, 43, 43, version, exp, body); e == nil || repo != nil {
		t.Fatal("wrong role")
	}
	s, j, _ := fixtureStore(t)
	qualify(t, s, &j)
	source := os.Getenv("REBORN_UPSTREAM_COMMIT")
	if source == "" && version == "1.104.7" {
		source = "cbc74fe48ef1b1649f69a4d9a602319427e25102"
	}
	j.Current.Upstream = version
	j.Current.Contract.Source = source
	must(t, s.save(j))
	q := contract(j.Active)
	q.Source = source
	repo, next, e := buildRelease(ctx, prior, keys, 43, 43, version, exp, body, q)
	must(t, e)
	if _, _, e := BuildRelease(ctx, next, keys, 43, 44, version, exp, body); e == nil {
		t.Fatal("serial reuse")
	}
	f.repo = repo
	seed, e := verifySeed(ctx, f.read, root, body, version)
	must(t, e)
	if seed.Revision != 43 || seed.Digest != digest(body) {
		t.Fatal("incorrect seed")
	}
	t.Run("local migration only", func(t *testing.T) {
		m, legacy, _ := fixtureStore(t)
		legacy.Active = seed.Digest
		legacy.Trust = Floor{}
		must(t, m.stage(seed.Digest, body))
		must(t, m.selectGeneration(seed.Digest))
		qualify(t, m, &legacy)
		legacy.Current = identity{}
		must(t, m.save(legacy))
		raw, e := json.Marshal(seed)
		must(t, e)
		must(t, atomic(m.bin("bootstrap.json"), raw, 0600))
		stale := legacy
		stale.Trust = seed
		stale.Trust.Revision++
		if _, ok := m.migrationSeed(stale); ok {
			t.Fatal("floor regression")
		}
		got, e := m.init()
		must(t, e)
		if !got.Current.matches(seed.Digest) {
			t.Fatal("exact migration refused")
		}
	})
	if _, e := verifySeed(ctx, f.read, root, body, version+"-mismatch"); e == nil {
		t.Fatal("wrong version")
	}
	if _, e := verifySeed(ctx, f.read, root, body[:100], version); e == nil {
		t.Fatal("wrong seed")
	}
	must(t, os.WriteFile(s.bin("root.json"), root, 0600))
	must(t, os.Mkdir(filepath.Join(s.dir, "scripts"), 0700))
	// Only the fixed shell fixtures execute. The ARM64 payload remains data.
	must(t, os.WriteFile(s.bin("tailscale"), []byte(`#!/bin/sh
echo '{"Version":"`+version+`-fixture","BackendState":"Running","Self":{"ID":"fixture","UserID":1},"TUN":true}'
`), 0700))
	must(t, os.WriteFile(filepath.Join(s.dir, "scripts", "tailscaled.service"), []byte(`#!/bin/sh
case "$1" in update-owned|update-quiesce|reactivate) ;; *) exit 2;; esac
 [ "$REBORN_LOCK_FD" = 3 ] && [ /proc/self/fd/3 -ef "${0%/*}/../lifecycle.lock" ]
`), 0700))
	must(t, s.run(ctx, "inspect", f.read))
	must(t, s.run(ctx, "check", f.read))
	if s.execute(ctx, "run", f.read, &approval{j.Active, j.Previous}) == nil {
		t.Fatal("target changed")
	}
	if s.execute(ctx, "run", f.read, &approval{j.Previous, next.Digest}) == nil {
		t.Fatal("active changed")
	}
	must(t, verify(s.live(), j.Active))
	t.Setenv("REBORN_SETTLE_HOURS", "6")
	must(t, s.run(ctx, "run", f.read))
	must(t, verify(s.live(), j.Active))
	t.Setenv("REBORN_SETTLE_HOURS", "0")
	must(t, s.execute(ctx, "run", f.read, &approval{j.Active, next.Digest}))
	must(t, verify(s.live(), next.Digest))
	if s.execute(ctx, "rollback", f.read, &approval{next.Digest, j.Previous}) == nil {
		t.Fatal("fallback changed")
	}
	must(t, verify(s.live(), next.Digest))
	statePath := filepath.Join(s.dir, "tailscaled.state")
	must(t, atomic(statePath, []byte(syntheticState+" "), 0600))
	if !errors.Is(s.run(ctx, "rollback", nil), stateUnsafe) {
		t.Fatal("rollback after state mutation")
	}
	must(t, verify(s.live(), next.Digest))
	must(t, atomic(statePath, []byte(syntheticState), 0600))
	service := filepath.Join(s.dir, "scripts", "tailscaled.service")
	saved, e := os.ReadFile(service)
	must(t, e)
	must(t, atomic(service, []byte("#!/bin/sh\nexit 1\n"), 0700))
	if !errors.Is(s.run(ctx, "rollback", nil), wrongRuntime) {
		t.Fatal("unexpected owner accepted")
	}
	must(t, atomic(service, saved, 0700))
	must(t, s.execute(ctx, "rollback", f.read, &approval{next.Digest, j.Active}))
	must(t, verify(s.live(), j.Active))
	final, e := s.load()
	must(t, e)
	if final.Trust.Revision != 43 || final.Pending != "" {
		t.Fatal("lost floor or incomplete transaction")
	}
}

func TestConfirmationInput(t *testing.T) {
	current := digest([]byte("old"))
	target := digest([]byte("new"))
	b, e := json.Marshal(approval{current, target})
	must(t, e)
	got, e := readApproval(strings.NewReader(string(b)))
	must(t, e)
	if got.Active != current || got.Target != target {
		t.Fatal("changed confirmation")
	}
	for _, bad := range []string{"", string(b) + "{}", strings.Replace(string(b), target, current, 1), strings.Replace(string(b), "Target", "target", 1), strings.Repeat(" ", 513) + string(b), strings.Replace(string(b), "{", `{"Active":"",`, 1)} {
		if _, e := readApproval(strings.NewReader(bad)); e == nil {
			t.Fatal("invalid approval")
		}
	}
}
