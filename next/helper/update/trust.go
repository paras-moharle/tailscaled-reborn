// Package update implements Reborn's restricted, single-target TUF client.
// Only the module bootstrap supplies the initial root. No trust on first use.
package update

import (
	"bytes"
	"context"
	"crypto/sha256"
	"debug/elf"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"go/version"
	"io"
	"net/http"
	"regexp"
	"strings"
	"time"

	"github.com/theupdateframework/go-tuf/v2/metadata"
	"github.com/theupdateframework/go-tuf/v2/metadata/trustedmetadata"
)

const target = "tailscaled-arm64"
const maxMeta = 1 << 20
const maxBinary = 96 << 20

var stable = regexp.MustCompile(`^(0|[1-9][0-9]{0,5})(\.(0|[1-9][0-9]{0,5})){2}$`)
var rejected = errors.New("update verification failed")
var missing = errors.New("metadata not found")

type source func(context.Context, string, int64) ([]byte, error)

// Keep TUF metadata in the small updates branch. Engine bytes live in
// digest-tagged release assets, never in the Git object history.
func distributionURL(name string) (string, error) {
	const project = "paras-moharle/tailscaled-reborn"
	if strings.HasPrefix(name, "metadata/") && !strings.ContainsAny(name[9:], "/?#%") && strings.HasSuffix(name, ".json") {
		return "https://raw.githubusercontent.com/" + project + "/updates/" + name, nil
	}
	id := strings.TrimSuffix(strings.TrimPrefix(name, "targets/"), "."+target)
	if !valid(id) || name != "targets/"+id+"."+target {
		return "", rejected
	}
	return "https://github.com/" + project + "/releases/download/engine-" + id + "/" + target, nil
}

func releaseRedirect(req *http.Request, via []*http.Request) error {
	u := req.URL
	if len(via) != 1 || via[0].URL.Host != "github.com" || u.Scheme != "https" || u.User != nil ||
		(u.Host != "release-assets.githubusercontent.com" && u.Host != "objects.githubusercontent.com") {
		return rejected
	}
	return nil
}
func remote(ctx context.Context, name string, limit int64) ([]byte, error) {
	addr, err := distributionURL(name)
	if err != nil {
		return nil, err
	}
	req, err := http.NewRequestWithContext(ctx, "GET", addr, nil)
	if err != nil {
		return nil, err
	}
	client := http.Client{Timeout: 2 * time.Minute, CheckRedirect: releaseRedirect}
	res, err := client.Do(req)
	if err != nil {
		return nil, offline
	}
	defer res.Body.Close()
	if res.StatusCode == 404 {
		return nil, missing
	}
	if res.StatusCode == 429 || res.StatusCode >= 500 {
		return nil, offline
	}
	if res.StatusCode != 200 || res.ContentLength > limit {
		return nil, rejected
	}
	if strings.HasPrefix(name, "targets/") {
		return engineBody(ctx, res.Body, limit)
	}
	return bounded(res.Body, limit)
}
func bounded(r io.Reader, n int64) ([]byte, error) {
	b, err := io.ReadAll(io.LimitReader(r, n+1))
	if err != nil || int64(len(b)) > n {
		return nil, rejected
	}
	return b, nil
}

// Reject duplicate members including escaped aliases before signature parsing.
func unique(b []byte) bool {
	d := json.NewDecoder(bytes.NewReader(b))
	d.UseNumber()
	var value func(int) bool
	value = func(depth int) bool {
		if depth > 40 {
			return false
		}
		token, err := d.Token()
		if err != nil {
			return false
		}
		if token != json.Delim('{') && token != json.Delim('[') {
			return true
		}
		fields := map[string]bool{}
		for d.More() {
			if token == json.Delim('{') {
				k, err := d.Token()
				key, ok := k.(string)
				if err != nil || !ok || fields[key] {
					return false
				}
				fields[key] = true
			}
			if !value(depth + 1) {
				return false
			}
		}
		_, err = d.Token()
		return err == nil
	}
	if !value(0) {
		return false
	}
	_, e := d.Token()
	return e == io.EOF
}

type Policy struct {
	Version              string
	Revision             int64
	ABI, Schema, Product string
	Protocol             int
}
type Floor struct {
	Qualification                                    *Qualification `json:",omitempty"`
	Bytes                                            int64          `json:",omitempty"`
	Upstream                                         string         `json:",omitempty"`
	Root                                             []byte
	Timestamp, Snapshot, Targets, Revision           int64
	TimestampHash, SnapshotHash, TargetsHash, Digest string
}
type candidate struct {
	version string
	Floor
	info *metadata.TargetFiles
}

func digest(b []byte) string { h := sha256.Sum256(b); return hex.EncodeToString(h[:]) }
func monotonic(v, prior int64, h, old string) bool {
	return v > 0 && (v > prior || (v == prior && h == old))
}
func rootPolicy(r *metadata.Metadata[metadata.RootType]) bool {
	if !r.Signed.ConsistentSnapshot {
		return false
	}
	used := map[string]bool{}
	for _, name := range []string{"root", "targets", "snapshot", "timestamp"} {
		role := r.Signed.Roles[name]
		if role == nil || role.Threshold < 1 || role.Threshold > len(role.KeyIDs) {
			return false
		}
		if name == "root" && (role.Threshold < 2 || len(role.KeyIDs) < 3) {
			return false
		}
		for _, id := range role.KeyIDs {
			key := r.Signed.Keys[id]
			if key == nil || key.Type != "ed25519" || used[id] {
				return false
			}
			if actual, err := key.ID(); err != nil || actual != id {
				return false
			}
			used[id] = true
		}
	}
	return true
}
func refresh(ctx context.Context, s source, prior Floor) (candidate, error) {
	var zero candidate
	if len(prior.Root) > maxMeta || !unique(prior.Root) {
		return zero, rejected
	}
	t, err := trustedmetadata.New(prior.Root)
	if err != nil || !rootPolicy(t.Root) {
		return zero, rejected
	}
	next := prior
	for i := 0; ; i++ {
		if i >= 32 {
			return zero, rejected
		}
		raw, e := s(ctx, fmt.Sprintf("metadata/%d.root.json", t.Root.Signed.Version+1), maxMeta)
		if errors.Is(e, missing) {
			break
		}
		if e != nil {
			return zero, e
		}
		if !unique(raw) {
			return zero, rejected
		}
		root, e := t.UpdateRoot(raw)
		if e != nil || !rootPolicy(root) {
			return zero, rejected
		}
		next.Root = raw
	}
	b, e := s(ctx, "metadata/timestamp.json", maxMeta)
	if e != nil {
		return zero, e
	}
	if !unique(b) {
		return zero, rejected
	}
	ts, e := t.UpdateTimestamp(b)
	if errors.Is(e, &metadata.ErrExpiredMetadata{}) {
		return zero, expired
	}
	if e != nil || !monotonic(ts.Signed.Version, prior.Timestamp, digest(b), prior.TimestampHash) {
		return zero, rejected
	}
	next.Timestamp, next.TimestampHash = ts.Signed.Version, digest(b)
	read := func(role string, m *metadata.MetaFiles) ([]byte, error) {
		if m == nil || m.Version < 1 || m.Length < 1 || m.Length > maxMeta || len(m.Hashes["sha256"]) != 32 {
			return nil, rejected
		}
		b, e := s(ctx, fmt.Sprintf("metadata/%d.%s.json", m.Version, role), m.Length)
		if e != nil {
			return nil, e
		}
		if !unique(b) || m.VerifyLengthHashes(b) != nil {
			return nil, rejected
		}
		return b, nil
	}
	b, e = read("snapshot", ts.Signed.Meta["snapshot.json"])
	if e != nil {
		return zero, e
	}
	snap, e := t.UpdateSnapshot(b, false)
	if errors.Is(e, &metadata.ErrExpiredMetadata{}) {
		return zero, expired
	}
	if e != nil || !monotonic(snap.Signed.Version, prior.Snapshot, digest(b), prior.SnapshotHash) {
		return zero, rejected
	}
	next.Snapshot, next.SnapshotHash = snap.Signed.Version, digest(b)
	b, e = read("targets", snap.Signed.Meta["targets.json"])
	if e != nil {
		return zero, e
	}
	targets, e := t.UpdateTargets(b)
	if errors.Is(e, &metadata.ErrExpiredMetadata{}) {
		return zero, expired
	}
	if e != nil || !monotonic(targets.Signed.Version, prior.Targets, digest(b), prior.TargetsHash) {
		return zero, rejected
	}
	next.Targets, next.TargetsHash = targets.Signed.Version, digest(b)
	f := targets.Signed.Targets[target]
	if f == nil || f.Custom == nil || f.Length < 64 || f.Length > maxBinary || len(f.Hashes["sha256"]) != 32 {
		return zero, rejected
	}
	var p manifest
	decoder := json.NewDecoder(bytes.NewReader(*f.Custom))
	decoder.DisallowUnknownFields()
	if decoder.Decode(&p) != nil || !stable.MatchString(p.Version) || p.Product != "tailscaled-reborn" || p.ABI != "android-arm64" || p.Schema != "reborn-v1" || p.Protocol != 1 {
		return zero, rejected
	}
	q := p.Qualification
	if q != nil && !q.valid() {
		return zero, incompatible
	}
	if prior.Qualification != nil && (q == nil || q.Channel != prior.Qualification.Channel ||
		p.Revision == prior.Revision && !sameContract(q, prior.Qualification) ||
		p.Version == prior.Upstream && p.Revision > prior.Revision && q.Patch <= prior.Qualification.Patch) {
		return zero, incompatible
	}
	next.Qualification = q
	next.Bytes = f.Length
	next.Digest = hex.EncodeToString(f.Hashes["sha256"])
	// Metadata renewal can advance serials without changing the release.
	// An increasing release revision must never mask an upstream downgrade.
	if prior.Upstream != "" && (!stable.MatchString(prior.Upstream) ||
		version.Compare("go"+p.Version, "go"+prior.Upstream) < 0 ||
		p.Revision == prior.Revision && p.Version != prior.Upstream) {
		return zero, rejected
	}
	next.Upstream = p.Version
	next.Revision = p.Revision
	if !monotonic(p.Revision, prior.Revision, next.Digest, prior.Digest) {
		return zero, rejected
	}
	return candidate{p.Version, next, f}, nil
}

func (c candidate) download(ctx context.Context, s source) ([]byte, error) {
	b, e := s(ctx, "targets/"+c.Digest+"."+target, c.info.Length)
	if e != nil {
		return nil, e
	}
	if o, ok := ctx.Value(monitorKey{}).(*operation); ok {
		if err := o.phase("verifying"); err != nil {
			return nil, err
		}
	}
	if c.info.VerifyLengthHashes(b) != nil || digest(b) != c.Digest {
		return nil, rejected
	}
	return b, nil
}
func android(b []byte) bool {
	file, e := elf.NewFile(bytes.NewReader(b))
	if e != nil || file.Machine != elf.EM_AARCH64 || file.Class != elf.ELFCLASS64 || file.Data != elf.ELFDATA2LSB || file.Type != elf.ET_DYN {
		return false
	}
	interpreter, code := false, false
	for _, p := range file.Progs {
		if p.Off > uint64(len(b)) || p.Filesz > uint64(len(b))-p.Off {
			return false
		}
		if p.Type == elf.PT_INTERP {
			if interpreter || string(b[p.Off:p.Off+p.Filesz]) != "/system/bin/linker64\x00" {
				return false
			}
			interpreter = true
		}
		if p.Type == elf.PT_LOAD && p.Flags&elf.PF_X != 0 && p.Filesz > 0 {
			code = true
		}
	}
	return interpreter && code
}
