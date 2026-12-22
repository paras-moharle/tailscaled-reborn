package update

import (
	"bytes"
	"encoding/json"
	"errors"
	"go/version"
	"os"
	"path/filepath"
	"strings"
)

// Trust tracks the newest feed, not necessarily what is running. Keep the
// signed release identity with each committed digest, even after rollback.
type identity struct {
	Digest, Upstream string
	Revision         int64
	Contract         *Qualification
}

func (f Floor) identity() identity {
	return identity{f.Digest, f.Upstream, f.Revision, f.Qualification}
}
func (i identity) matches(id string) bool {
	return valid(id) && i.Digest == id && stable.MatchString(i.Upstream) && i.Revision > 0 && i.Contract.valid()
}
func (from identity) permits(to identity) bool {
	if !from.matches(from.Digest) || !to.matches(to.Digest) || from.Contract.Channel != to.Contract.Channel {
		return false
	}
	if from.Digest == to.Digest {
		return from.Revision == to.Revision && from.Upstream == to.Upstream && sameContract(from.Contract, to.Contract)
	}
	if !to.Contract.accepts(from.Digest) || to.Revision <= from.Revision {
		return false
	}
	cmp := version.Compare("go"+to.Upstream, "go"+from.Upstream)
	return cmp > 0 || cmp == 0 && to.Contract.Patch > from.Contract.Patch && to.Contract.Source == from.Contract.Source
}

var upgradeRequired = errors.New("qualified module bootstrap required")
var stateUnsafe = errors.New("state compatibility unconfirmed")
var wrongRuntime = errors.New("running generation mismatch")

func (j journal) transition(next string, rollback bool) (identity, error) {
	if !j.Current.matches(j.Active) {
		return identity{}, upgradeRequired
	}
	if rollback {
		// Reverse only the exact committed bidirectional edge. A later check
		// cannot replace its evidence or authorize a different rollback.
		if next != j.Previous || !j.Fallback.matches(next) || !j.Fallback.permits(j.Current) || !valid(j.RollbackState) {
			return identity{}, stateUnsafe
		}
		return j.Fallback, nil
	}
	target := j.Trust.identity()
	if !target.matches(next) || !j.Current.permits(target) {
		return identity{}, incompatible
	}
	return target, nil
}

func executable(path, id string) bool {
	st, err := os.Lstat(path)
	return err == nil && st.Mode().IsRegular() && st.Mode().Perm()&0122 == 0100 && verify(path, id) == nil
}

func (s store) migrationSeed(j journal) (Floor, bool) {
	var seed Floor
	raw, err := readPrivate(s.bin("bootstrap.json"), 2*maxMeta)
	if err != nil || !unique(raw) || json.Unmarshal(raw, &seed) != nil || !seed.identity().matches(j.Active) || seed.Qualification.Channel != "stable" || len(seed.Root) == 0 {
		return Floor{}, false
	}
	old := j.Trust
	if old.Revision > 0 && (!bytes.Equal(old.Root, seed.Root) || !monotonic(seed.Revision, old.Revision, seed.Digest, old.Digest) ||
		!monotonic(seed.Timestamp, old.Timestamp, seed.TimestampHash, old.TimestampHash) || !monotonic(seed.Snapshot, old.Snapshot, seed.SnapshotHash, old.SnapshotHash) ||
		!monotonic(seed.Targets, old.Targets, seed.TargetsHash, old.TargetsHash) || old.Upstream != "" && version.Compare("go"+seed.Upstream, "go"+old.Upstream) < 0) {
		return Floor{}, false
	}
	body, err := readPrivate(s.bin("reborn-controller"), maxBinary)
	return seed, err == nil && digest(body) == j.Active && validateEngine(body, seed.Upstream, seed.Qualification.Source) && executable(s.live(), j.Active) && executable(s.path(j.Active), j.Active) && s.module() == nil
}

func (s store) module() error {
	if _, err := os.Lstat(filepath.Join(s.dir, ".install-pending")); !errors.Is(err, os.ErrNotExist) {
		return upgradeRequired
	}
	dir := os.Getenv("TS_MOD_DIR")
	if !filepath.IsAbs(dir) {
		return upgradeRequired
	}
	raw, e := readPrivate(filepath.Join(dir, "module.prop"), 64<<10)
	if e != nil {
		return upgradeRequired
	}
	var id, code string
	for _, line := range strings.Split(string(raw), "\n") {
		k, v, _ := strings.Cut(line, "=")
		switch k {
		case "id":
			id = v
		case "versionCode":
			code = v
		}
	}
	if id != "paras-tailscaled" || code != "02000000" {
		return upgradeRequired
	}
	pin, e := readPrivate(s.bin("controller.sha256"), 128)
	if e != nil || !executable(s.bin("reborn-controller"), strings.TrimSpace(string(pin))) {
		return upgradeRequired
	}
	return nil
}

// No credential copies or automatic state restoration. Until a migration
// is separately qualified, the rollback reader must see the identical bytes.
func (s store) fingerprint() (string, error) {
	f, e := regular(filepath.Join(s.dir, "tailscaled.state"))
	if e != nil {
		return "", stateUnsafe
	}
	defer f.Close()
	st, e := f.Stat()
	if e != nil || st.Mode().Perm()&0077 != 0 {
		return "", stateUnsafe
	}
	b, e := bounded(f, 8<<20)
	if e != nil || !unique(b) {
		return "", stateUnsafe
	}
	var state map[string][]byte
	if json.Unmarshal(b, &state) != nil || len(state) == 0 {
		return "", stateUnsafe
	}
	var profiles map[string]struct{ ID, Key string }
	if raw, ok := state["_profiles"]; ok && (!unique(raw) || json.Unmarshal(raw, &profiles) != nil || profiles == nil) {
		return "", stateUnsafe
	}
	current := string(state["_current-profile"])
	found := current == ""
	seen := map[string]bool{}
	for id, p := range profiles {
		raw := state[p.Key]
		var prefs map[string]json.RawMessage
		if id == "" || p.ID != id || p.Key != "profile-"+id || seen[p.Key] || !unique(raw) || json.Unmarshal(raw, &prefs) != nil || len(prefs) == 0 {
			return "", stateUnsafe
		}
		seen[p.Key] = true
		found = found || current == p.Key
	}
	// The pinned readers use MachinePrivate.MarshalText. Never log the value.
	raw, present := state["_machinekey"]
	key, prefix := strings.CutPrefix(string(raw), "privkey:")
	if !found || (!present && len(profiles) > 0) || (present && (!prefix || !valid(key) || key == strings.Repeat("0", 64))) {
		return "", stateUnsafe
	}
	return digest(b), nil
}

func (s store) unchanged(expected string) bool {
	got, e := s.fingerprint()
	return e == nil && valid(expected) && got == expected
}
