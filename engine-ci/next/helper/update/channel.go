package update

import (
	"bytes"
	"context"
	"debug/buildinfo"
	"encoding/json"
	"fmt"
	m "github.com/theupdateframework/go-tuf/v2/metadata"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"time"
)

// This bundle contract identifies the module scripts, controller, CLI,
// companion and bidirectional state reader as one compatibility boundary.
const Bundle = "paras-tailscaled/02000000:controller2:cli2:app2:filestore1"

type Qualification struct {
	Channel, Bundle, Source, Reborn, Evidence string
	Patch                                     int64
	From                                      []string
}
type manifest struct {
	Policy
	Qualification *Qualification `json:",omitempty"`
}

var commitID = regexp.MustCompile("^[0-9a-f]{40}$")

func (q *Qualification) valid() bool {
	if q == nil || q.Bundle != Bundle || !valid(q.Evidence) || !commitID.MatchString(q.Source) || !commitID.MatchString(q.Reborn) || q.Patch < 1 || q.Patch > 999999 || len(q.From) > 64 || (q.Channel != "stable" && q.Channel != "canary") {
		return false
	}
	seen := map[string]bool{}
	for _, id := range q.From {
		if !valid(id) || seen[id] {
			return false
		}
		seen[id] = true
	}
	return true
}
func (q *Qualification) accepts(id string) bool { return q.valid() && slices.Contains(q.From, id) }
func validateEngine(body []byte, version, commit string) bool {
	if !android(body) || !stable.MatchString(version) || !commitID.MatchString(commit) {
		return false
	}
	info, e := buildinfo.Read(bytes.NewReader(body))
	if e != nil || info.Path != "tailscale.com/cmd/tailscaled" {
		return false
	}
	settings := map[string]string{}
	for _, s := range info.Settings {
		settings[s.Key] = s.Value
	}
	if settings["GOOS"] != "android" || settings["GOARCH"] != "arm64" || settings["CGO_ENABLED"] != "0" {
		return false
	}
	for _, s := range []string{version + "-", commit, "tailbridge/status/update.Main", "rebornbridge.ADBRelay", "rebornbridge.collectWaiting", "rebornbridge.publishStream", "adb-tailnet-v1", "drive-read-v2", "drive-create-v1", "dns-policy-v1", "session-v2", "service-v1", "network-inspect-v1", "send-v1", "receipts-v1"} {
		if !bytes.Contains(body, []byte(s)) {
			return false
		}
	}
	return true
}

type Plan struct {
	Qualification
	Version, Digest  string
	Revision, Serial int64
	Expires          time.Time
	TimestampExpires *time.Time `json:",omitempty"`
}

func (p Plan) verify(body []byte) bool {
	return p.Qualification.valid() && p.Digest == digest(body) && validateEngine(body, p.Version, p.Source) && p.Expires.After(time.Now().Add(time.Hour)) && p.Expires.Before(time.Now().Add(31*24*time.Hour))
}
func diskSource(root string) source {
	return func(ctx context.Context, path string, n int64) ([]byte, error) {
		if !filepath.IsLocal(path) || ctx.Err() != nil {
			return nil, rejected
		}
		b, e := readPrivate(filepath.Join(root, path), n)
		if os.IsNotExist(e) {
			return nil, missing
		}
		return b, e
	}
}

// Owner-run export only. Never contact GitHub, sign roots or execute a candidate.
// Output is a new directory, ready for review before an atomic feed promotion.
func Export(ctx context.Context, prior Floor, keys RoleSigners, plan []byte, body []byte, canaryDir, out string) error {
	var p Plan
	d := json.NewDecoder(bytes.NewReader(plan))
	d.DisallowUnknownFields()
	if !unique(plan) || d.Decode(&p) != nil || !p.verify(body) {
		return rejected
	}
	targetID := identity{p.Digest, p.Version, p.Revision, &p.Qualification}
	if prior.Digest != "" && !prior.identity().permits(targetID) {
		return incompatible
	}
	if p.Channel == "stable" && prior.Digest != p.Digest {
		src := diskSource(canaryDir)
		c, e := refresh(ctx, src, Floor{Root: prior.Root})
		if e != nil || c.Digest != p.Digest || c.version != p.Version || c.Revision != p.Revision || !c.Qualification.valid() || c.Qualification.Channel != "canary" {
			return rejected
		}
		q := p.Qualification
		q.Channel = "canary"
		if !sameContract(&q, c.Qualification) {
			return rejected
		}
		if _, e = c.download(ctx, src); e != nil {
			return e
		}
	}
	repo, f, e := buildRelease(ctx, prior, keys, p.Serial, p.Revision, p.Version, p.Expires, body, &p.Qualification)
	if e != nil {
		return e
	}
	if p.TimestampExpires != nil {
		if p.Channel != "stable" || !p.TimestampExpires.After(time.Now().Add(time.Hour)) || !p.TimestampExpires.Before(p.Expires) {
			return rejected
		}
		stamp := m.Timestamp(*p.TimestampExpires)
		stamp.Signed.Version = p.Serial
		stamp.Signed.Meta["snapshot.json"] = link(repo[fmt.Sprintf("metadata/%d.snapshot.json", p.Serial)], p.Serial)
		ts, err := signRole(stamp, keys.Timestamp)
		if err != nil {
			return err
		}
		repo["metadata/timestamp.json"] = ts
		f.TimestampHash = digest(ts)
	}
	raw, e := json.Marshal(f)
	if e != nil {
		return e
	}
	if _, e = os.Lstat(out); !os.IsNotExist(e) {
		return rejected
	}
	tmp, e := os.MkdirTemp(filepath.Dir(out), ".publication-")
	if e != nil {
		return e
	}
	defer os.RemoveAll(tmp)
	repo["floor.json"] = raw
	for name, b := range repo {
		path := filepath.Join(tmp, name)
		if e = os.MkdirAll(filepath.Dir(path), 0700); e != nil {
			return e
		}
		if e = atomic(path, b, 0600); e != nil {
			return e
		}
	}
	src := diskSource(tmp)
	c, e := refresh(ctx, src, prior)
	if e != nil {
		return e
	}
	if _, e = c.download(ctx, src); e != nil {
		return e
	}
	if e = os.Rename(tmp, out); e != nil {
		return e
	}
	return syncDir(filepath.Dir(out))
}
func sameContract(a, b *Qualification) bool {
	x, _ := json.Marshal(a)
	y, _ := json.Marshal(b)
	return bytes.Equal(x, y)
}
