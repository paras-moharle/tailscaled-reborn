package update

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/json"
	"fmt"
	"reflect"
	"time"

	"github.com/sigstore/sigstore/pkg/signature"
	m "github.com/theupdateframework/go-tuf/v2/metadata"
)

// RoleSigners deliberately has no root signer. Callers control key custody.
type RoleSigners struct{ Targets, Snapshot, Timestamp signature.Signer }

// BuildRelease produces an in-memory publication set. Supply the latest trusted
// floor, including any verified root rotations. Publish timestamp last.
func BuildRelease(ctx context.Context, prior Floor, keys RoleSigners, serial, revision int64, version string, expires time.Time, body []byte) (map[string][]byte, Floor, error) {
	return buildRelease(ctx, prior, keys, serial, revision, version, expires, body, nil)
}
func buildRelease(ctx context.Context, prior Floor, keys RoleSigners, serial, revision int64, version string, expires time.Time, body []byte, q *Qualification) (map[string][]byte, Floor, error) {
	if ctx.Err() != nil || serial <= prior.Timestamp || serial <= prior.Snapshot || serial <= prior.Targets ||
		revision < 1 || revision < prior.Revision || (revision == prior.Revision && digest(body) != prior.Digest) ||
		!stable.MatchString(version) || keys.Targets == nil || keys.Snapshot == nil || keys.Timestamp == nil ||
		!expires.After(time.Now()) || len(body) > maxBinary || !android(body) {
		return nil, prior, rejected
	}
	p := Policy{version, revision, "android-arm64", "reborn-v1", "tailscaled-reborn", 1}
	repo, e := encodeQualified(keys, serial, p, expires, body, q)
	if e != nil {
		return nil, prior, e
	}
	read := func(ctx context.Context, path string, limit int64) ([]byte, error) {
		if ctx.Err() != nil {
			return nil, ctx.Err()
		}
		b, ok := repo[path]
		if !ok {
			return nil, missing
		}
		return bounded(bytes.NewReader(b), limit)
	}
	c, e := refresh(ctx, read, prior)
	if e != nil {
		return nil, prior, e
	}
	if _, e = c.download(ctx, read); e != nil {
		return nil, prior, e
	}
	return repo, c.Floor, nil
}
func signRole[T m.Roles](meta *m.Metadata[T], key signature.Signer) ([]byte, error) {
	if _, e := meta.Sign(key); e != nil {
		return nil, e
	}
	return meta.ToBytes(false)
}
func link(b []byte, n int64) *m.MetaFiles {
	h := sha256.Sum256(b)
	return &m.MetaFiles{Version: n, Length: int64(len(b)), Hashes: m.Hashes{"sha256": h[:]}}
}
func encodeRelease(keys RoleSigners, v int64, p Policy, expires time.Time, body []byte) (map[string][]byte, error) {
	return encodeQualified(keys, v, p, expires, body, nil)
}
func encodeQualified(keys RoleSigners, v int64, p Policy, expires time.Time, body []byte, q *Qualification) (map[string][]byte, error) {
	repo := make(map[string][]byte)
	info, e := m.TargetFile().FromBytes(target, body, "sha256")
	if e != nil {
		return nil, e
	}
	custom, e := json.Marshal(manifest{p, q})
	if e != nil {
		return nil, e
	}
	raw := json.RawMessage(custom)
	info.Custom = &raw
	tg := m.Targets(expires)
	tg.Signed.Version = v
	tg.Signed.Targets[target] = info
	a, e := signRole(tg, keys.Targets)
	if e != nil {
		return nil, e
	}
	sn := m.Snapshot(expires)
	sn.Signed.Version = v
	sn.Signed.Meta["targets.json"] = link(a, v)
	b, e := signRole(sn, keys.Snapshot)
	if e != nil {
		return nil, e
	}
	ts := m.Timestamp(expires)
	ts.Signed.Version = v
	ts.Signed.Meta["snapshot.json"] = link(b, v)
	repo[fmt.Sprintf("metadata/%d.targets.json", v)] = a
	repo[fmt.Sprintf("metadata/%d.snapshot.json", v)] = b
	stamp, e := signRole(ts, keys.Timestamp)
	if e != nil {
		return nil, e
	}
	repo["metadata/timestamp.json"] = stamp
	repo["targets/"+digest(body)+"."+target] = body
	return repo, nil
}

// VerifySeed binds a reviewed release pin to the independently signed live
// channel before either module variant is distributed.
func VerifySeed(ctx context.Context, root, engine []byte, version string) (Floor, error) {
	f, e := verifySeed(ctx, remote, root, engine, version)
	if e != nil {
		return Floor{}, e
	}
	if !f.identity().matches(digest(engine)) || f.Qualification.Channel != "stable" || !validateEngine(engine, version, f.Qualification.Source) {
		return Floor{}, incompatible
	}
	return f, nil
}
func verifySeed(ctx context.Context, src source, root, engine []byte, version string) (Floor, error) {
	c, e := refresh(ctx, src, Floor{Root: root})
	if e != nil || c.version != version || c.Digest != digest(engine) || !android(engine) || !bytes.Contains(engine, []byte("tailbridge/status/update.Main")) {
		return Floor{}, rejected
	}
	if _, e = c.download(ctx, src); e != nil {
		return Floor{}, e
	}
	return c.Floor, nil
}

// TimestampDelta signs only a link to an already authenticated snapshot.
// The caller must pin the current approved floor independently of the mirror.
// No online caller controls target bytes, snapshot contents or the outer deadline.
func TimestampDelta(ctx context.Context, dir string, prior Floor, key signature.Signer) ([]byte, Floor, error) {
	src := diskSource(dir)
	c, err := refresh(ctx, src, prior)
	if err != nil || !reflect.DeepEqual(c.Floor, prior) || !prior.identity().matches(prior.Digest) || prior.Qualification.Channel != "stable" || key == nil {
		return nil, prior, rejected
	}
	old, err := src(ctx, "metadata/timestamp.json", maxMeta)
	if err != nil || digest(old) != prior.TimestampHash {
		return nil, prior, rejected
	}
	sn, err := src(ctx, fmt.Sprintf("metadata/%d.snapshot.json", prior.Snapshot), maxMeta)
	if err != nil || digest(sn) != prior.SnapshotHash {
		return nil, prior, rejected
	}
	tg, err := src(ctx, fmt.Sprintf("metadata/%d.targets.json", prior.Targets), maxMeta)
	if err != nil || digest(tg) != prior.TargetsHash {
		return nil, prior, rejected
	}
	var prev, meta struct{ Signed struct{ Expires time.Time } }
	if json.Unmarshal(old, &prev) != nil {
		return nil, prior, rejected
	}
	until := time.Now().UTC().Add(14 * 24 * time.Hour).Truncate(time.Second)
	for _, raw := range [][]byte{sn, tg, prior.Root} {
		meta.Signed.Expires = time.Time{}
		if json.Unmarshal(raw, &meta) != nil {
			return nil, prior, rejected
		}
		if meta.Signed.Expires.Before(until) {
			until = meta.Signed.Expires
		}
	}
	if !until.After(prev.Signed.Expires.Add(time.Hour)) || prior.Timestamp >= 1<<62 {
		return nil, prior, rejected
	}
	stamp := m.Timestamp(until)
	stamp.Signed.Version = prior.Timestamp + 1
	stamp.Signed.Meta["snapshot.json"] = link(sn, prior.Snapshot)
	b, err := signRole(stamp, key)
	if err != nil {
		return nil, prior, err
	}
	read := func(ctx context.Context, path string, n int64) ([]byte, error) {
		if path == "metadata/timestamp.json" {
			return b, nil
		}
		return src(ctx, path, n)
	}
	next, err := refresh(ctx, read, prior)
	expected := prior
	expected.Timestamp++
	expected.TimestampHash = digest(b)
	if err != nil || !reflect.DeepEqual(next.Floor, expected) {
		return nil, prior, rejected
	}
	return b, expected, nil
}
