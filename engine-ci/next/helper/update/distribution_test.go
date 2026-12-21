package update

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"testing"
	"time"
)

// Exercise the controller's reader, not a second TUF implementation.
func TestSignedDistribution(t *testing.T) {
	chain := os.Getenv("REBORN_TEST_FEEDS")
	if chain == "" {
		t.Skip("requires disposable publisher snapshots")
	}
	var prior Floor
	var previous []byte
	raw, e := os.ReadFile(os.Getenv("REBORN_TEST_ROOT"))
	must(t, e)
	prior.Root = raw
	for _, dir := range filepath.SplitList(chain) {
		src := diskSource(dir)
		if raw, err := os.ReadFile(filepath.Join(dir, "prior.json")); err == nil {
			var pinned Floor
			must(t, json.Unmarshal(raw, &pinned))
			if prior.Digest != "" && !reflect.DeepEqual(prior, pinned) {
				t.Fatal("parent mismatch")
			}
			prior = pinned
		} else if !errors.Is(err, os.ErrNotExist) {
			t.Fatal(err)
		}
		fresh, e := refresh(t.Context(), src, Floor{Root: raw})
		must(t, e)

		c, e := refresh(t.Context(), src, prior)
		must(t, e)
		if prior.Digest != "" && !prior.identity().permits(c.identity()) {
			t.Fatal("transition not qualified")
		}
		body, e := c.download(t.Context(), src)
		must(t, e)
		if c.Qualification.Channel != "stable" || !validateEngine(body, c.version, c.Qualification.Source) {
			t.Fatal("not stable integrated engine")
		}
		seed, e := verifySeed(t.Context(), src, raw, body, c.version)
		must(t, e)
		if !reflect.DeepEqual(seed, c.Floor) {
			t.Fatal("installer seed drift")
		}
		var exported Floor
		b, e := os.ReadFile(filepath.Join(dir, "floor.json"))
		must(t, e)
		must(t, json.Unmarshal(b, &exported))
		if !reflect.DeepEqual(c.Floor, exported) || !reflect.DeepEqual(fresh.Floor, exported) {
			t.Fatal("floor mismatch")
		}
		if previous != nil && prior.Digest != c.Digest {
			exercisePair(t, prior, previous, c, src)
		}
		previous = body
		prior = c.Floor
	}
}

func TestDistributionRoutes(t *testing.T) {
	id := digest([]byte("engine"))
	url, e := distributionURL("targets/" + id + "." + target)
	must(t, e)
	if !strings.HasSuffix(url, "/engine-"+id+"/tailscaled-arm64") {
		t.Fatal(url)
	}
	for _, bad := range []string{"targets/../x", "metadata/../root.json", "targets/" + id, "https://example.org"} {
		if _, e := distributionURL(bad); e == nil {
			t.Fatal(bad)
		}
	}
	req := func(s string) *http.Request { r, e := http.NewRequest("GET", s, nil); must(t, e); return r }
	from := []*http.Request{req(url)}
	to := req("https://release-assets.githubusercontent.com/x")
	must(t, releaseRedirect(to, from))
	for _, s := range []string{"http://release-assets.githubusercontent.com/x", "https://example.org/x", "https://user@objects.githubusercontent.com/x", "https://objects.githubusercontent.com:8443/x"} {
		if releaseRedirect(req(s), from) == nil {
			t.Fatal(s)
		}
	}
	meta, e := distributionURL("metadata/timestamp.json")
	must(t, e)
	if releaseRedirect(to, []*http.Request{req(meta)}) == nil || releaseRedirect(to, append(from, to)) == nil {
		t.Fatal("unexpected redirect")
	}
}

// Drive real signed, ARM64 bytes through the shipping controller. Only the
// Android service and status interfaces are fixtures. No target is executed.
func exercisePair(t *testing.T, old Floor, body []byte, c candidate, src source) {
	t.Helper()
	s, j, _ := fixtureStore(t)
	must(t, s.stage(old.Digest, body))
	must(t, s.selectGeneration(old.Digest))
	j = journal{Active: old.Digest, Trust: old}
	qualify(t, s, &j)
	j.Current = old.identity()
	must(t, s.save(j))
	must(t, os.Mkdir(filepath.Join(s.dir, "scripts"), 0700))
	// Values interpolated here are restricted to the same strict decimal version
	// and lower-case digest grammar as the shipping controller.
	if !j.Current.matches(j.Active) || !c.identity().matches(c.Digest) {
		t.Fatal("invalid pair")
	}
	script := fmt.Sprintf(`#!/bin/sh
v=%s
if [ "${0%%/*}/tailscaled" -ef "${0%%/*}/../generations/%s" ]; then v=%s; fi
printf '{"Version":"%%s-fixture","BackendState":"Running","Self":{"ID":"synthetic","UserID":1},"TUN":true}' "$v"
`, old.Upstream, c.Digest, c.Upstream)
	must(t, atomic(s.bin("tailscale"), []byte(script), 0700))
	must(t, atomic(filepath.Join(s.dir, "scripts", "tailscaled.service"), []byte(`#!/bin/sh
case "$1" in update-owned|update-quiesce|reactivate) ;; *) exit 2;; esac
[ "$REBORN_LOCK_FD" = 3 ] && [ /proc/self/fd/3 -ef "${0%/*}/../lifecycle.lock" ]
`), 0700))
	for _, name := range []string{"accounts", "dns", "routes", "receipts", "drive", "adb", "queue", "headscale"} {
		path := filepath.Join(s.dir, name+".sentinel")
		must(t, atomic(path, []byte(name), 0600))
		t.Cleanup(func() {
			b, e := readPrivate(path, 512)
			if e != nil || string(b) != name {
				t.Error("changed sentinel", name)
			}
		})
	}
	ctx := t.Context()
	t.Setenv("REBORN_SETTLE_HOURS", "0")
	// A target that disappears halfway through transfer must not switch links.
	interrupted := func(ctx context.Context, path string, n int64) ([]byte, error) {
		if strings.HasPrefix(path, "targets/") {
			return []byte("partial"), offline
		}
		return src(ctx, path, n)
	}
	if !errors.Is(s.run(ctx, "run", interrupted), offline) {
		t.Fatal("ignored interruption")
	}
	must(t, verify(s.live(), j.Active))
	// Re-open the same private store as a new scheduled process. Advance
	// only persisted times; the host clock is never modified.
	scheduled := old.Upstream == c.Upstream
	due := func() {
		a := s.activity()
		a.Attempt = time.Now().Add(-25 * time.Hour).Unix()
		must(t, s.record(a))
	}
	if scheduled {
		must(t, s.writePolicy(strings.NewReader(`{"mode":"automatic","hours":24}`)))
		t.Setenv("REBORN_SETTLE_HOURS", "6")
		due()
		must(t, s.run(ctx, "scheduled", src))
		if s.activity().Result != "settling" {
			t.Fatal("settlement bypass")
		}
		must(t, verify(s.live(), j.Active))
		state, err := s.load()
		must(t, err)
		state.ObservedAt = time.Now().Add(-25 * time.Hour).Unix()
		must(t, s.save(state))
		due()
	}
	start := time.Now()
	if scheduled {
		must(t, (store{dir: s.dir}).run(ctx, "scheduled", src))
	} else {
		must(t, s.execute(ctx, "run", src, &approval{j.Active, c.Digest}))
	}
	apply := time.Since(start)
	must(t, verify(s.live(), c.Digest))
	next, e := s.load()
	must(t, e)
	if next.Pending != "" || next.Current.Digest != c.Digest || next.Fallback.Digest != old.Digest {
		t.Fatal("uncommitted generation")
	}
	start = time.Now()
	must(t, s.execute(ctx, "rollback", nil, &approval{c.Digest, j.Active}))
	t.Logf("%s r%d -> %s r%d controller %s reverse %s", old.Upstream, old.Qualification.Patch, c.Upstream, c.Qualification.Patch, apply, time.Since(start))
	must(t, verify(s.live(), j.Active))
	must(t, verify(s.bin("reborn-controller"), j.Active))
	if !errors.Is(s.run(ctx, "run", src), quarantined) {
		t.Fatal("repeated quarantine")
	}
	if scheduled {
		due()
		must(t, s.run(ctx, "scheduled", func(ctx context.Context, path string, n int64) ([]byte, error) {
			if strings.HasPrefix(path, "targets/") {
				t.Fatal("quarantine downloaded again")
			}
			return src(ctx, path, n)
		}))
		if s.activity().Result != "quarantined" {
			t.Fatal("lost quarantine")
		}
	}
	must(t, verify(s.live(), j.Active))
}
