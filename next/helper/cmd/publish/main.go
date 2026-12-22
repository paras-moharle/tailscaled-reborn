// Offline only. Trust anchors, prior floors and the reviewed plan hash come
// from the operator, never from a downloaded candidate.
package main

import (
	"bytes"
	"context"
	"crypto"
	"crypto/ed25519"
	"crypto/sha256"
	"crypto/x509"
	"encoding/json"
	"encoding/pem"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"time"

	"github.com/sigstore/sigstore/pkg/signature"
	m "github.com/theupdateframework/go-tuf/v2/metadata"
	"github.com/theupdateframework/go-tuf/v2/metadata/trustedmetadata"
	"tailbridge/status/update"
)

func check(err error) {
	if err != nil {
		panic(err)
	}
}
func need(ok bool, reason string) {
	if !ok {
		panic(errors.New(reason))
	}
}
func read(path string, limit int64) []byte {
	st, e := os.Lstat(path)
	check(e)
	need(st.Mode().IsRegular() && st.Size() > 0 && st.Size() <= limit, "invalid input file")
	b, e := os.ReadFile(path)
	check(e)
	return b
}
func hash(data []byte) string { return fmt.Sprintf("%x", sha256.Sum256(data)) }
func decode(b []byte, v any) {
	d := json.NewDecoder(bytes.NewReader(b))
	d.DisallowUnknownFields()
	check(d.Decode(v))
	need(d.Decode(new(any)) == io.EOF, "trailing input")
}
func key(path string) signature.Signer {
	st, e := os.Lstat(path)
	check(e)
	need(st.Mode().Perm()&0077 == 0, "private key permissions")
	return signer(read(path, 4096))
}
func signer(raw []byte) signature.Signer {
	p, rest := pem.Decode(raw)
	need(p != nil && p.Type == "PRIVATE KEY" && len(rest) == 0, "expected PKCS8")
	k, e := x509.ParsePKCS8PrivateKey(p.Bytes)
	check(e)
	_, ok := k.(ed25519.PrivateKey)
	need(ok, "expected Ed25519")
	s, e := signature.LoadSigner(k, crypto.Hash(0))
	check(e)
	return s
}
func root(args []string) {
	need(len(args) >= 5, "root PUBLIC_DIR PREVIOUS_ROOT_OR_DASH OUT SIGNER1 SIGNER2 [additional signers]")
	r, old := proposal(args[0], args[1], time.Now().UTC().Add(365*24*time.Hour))
	for _, path := range args[3:] {
		_, e := r.Sign(key(path))
		check(e)
	}
	finalize(r, old, args[2])
}
func proposal(pubDir, previous string, expiry time.Time) (*m.Metadata[m.RootType], *trustedmetadata.TrustedMetadata) {
	r := m.Root(expiry)
	for _, name := range []string{"root1", "root2", "root3", "targets", "snapshot", "timestamp"} {
		p, _ := pem.Decode(read(filepath.Join(pubDir, name+".pub"), 4096))
		need(p != nil, "invalid public key")
		pub, e := x509.ParsePKIXPublicKey(p.Bytes)
		check(e)
		_, ok := pub.(ed25519.PublicKey)
		need(ok, "expected Ed25519")
		k, e := m.KeyFromPublicKey(pub)
		check(e)
		role := name
		if strings.HasPrefix(name, "root") {
			role = "root"
		}
		check(r.Signed.AddKey(k, role))
	}
	r.Signed.Roles["root"].Threshold = 2
	need(len(r.Signed.Keys) == 6, "role keys must be distinct")
	var old *trustedmetadata.TrustedMetadata
	if previous != "-" {
		var e error
		old, e = trustedmetadata.New(read(previous, 1<<20))
		check(e)
		r.Signed.Version = old.Root.Signed.Version + 1
	}
	return r, old
}
func finalize(r *m.Metadata[m.RootType], old *trustedmetadata.TrustedMetadata, path string) {
	b, e := r.ToBytes(false)
	check(e)
	_, e = trustedmetadata.New(b)
	check(e)
	if old != nil {
		_, e = old.UpdateRoot(b)
		check(e)
	}
	writeNew(path, b)
}
func writeNew(path string, b []byte) {
	out, e := os.OpenFile(path, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
	check(e)
	_, e = out.Write(b)
	check(e)
	check(out.Sync())
	check(out.Close())
}

type evidence struct {
	Version, Source, Reborn, Digest, Bundle, Checks, Dependencies, Integrations, ModuleSum, Toolchain, StateFrom, StateCommit string
	Patch, When                                                                                                               int64
}

func export(args []string) {
	need(len(args) == 7, "export TRUSTED_FLOOR KEYS CANDIDATE PLAN REVIEWED_PLAN_SHA256 CANARY OUT")
	var prior update.Floor
	decode(read(args[0], 3<<20), &prior)
	plan := read(args[3], 1<<20)
	need(hash(plan) == args[4], "plan approval mismatch")
	var p update.Plan
	decode(plan, &p)
	artifact := func(name string, n int64) []byte { return read(filepath.Join(args[2], name), n) }
	raw := artifact("evidence.json", 1<<20)
	var ev evidence
	decode(raw, &ev)
	need(hash(raw) == p.Evidence && ev.Version == p.Version && ev.Source == p.Source && ev.Reborn == p.Reborn && ev.Digest == p.Digest && ev.Bundle == p.Bundle && ev.Patch == p.Patch, "candidate evidence mismatch")
	deps := artifact("dependencies.txt", 4<<20)
	need(regexp.MustCompile(`^[0-9a-f]{40}$`).MatchString(ev.StateCommit) && regexp.MustCompile(`^[0-9]+\.[0-9]+\.[0-9]+$`).MatchString(ev.StateFrom) && ev.Checks == "race+vet+python+arm64+prefs-v2" && ev.Toolchain == "go1.27.5" && strings.HasPrefix(ev.ModuleSum, "h1:") && hash(deps) == ev.Dependencies && hash(artifact("integrations.json", 4<<20)) == ev.Integrations, "missing or mismatched build gates")
	age := time.Since(time.Unix(ev.When, 0))
	need(age >= 0 && (age <= 14*24*time.Hour || prior.Digest == p.Digest && prior.Qualification != nil && prior.Qualification.Evidence == p.Evidence), "stale evidence")
	body := artifact("engine", 96<<20)
	need(hash(body) == p.Digest && bytes.Contains(body, []byte(fmt.Sprintf("%s-t%s-reborn.r%d", p.Version, short(p.Source), p.Patch))), "engine or patch stamp mismatch")
	load := func(role string) signature.Signer { return key(filepath.Join(args[1], role+".pem")) }
	keys := update.RoleSigners{Targets: load("targets"), Snapshot: load("snapshot"), Timestamp: load("timestamp")}
	check(update.Export(context.Background(), prior, keys, plan, body, args[5], args[6]))
}
func short(s string) string { need(len(s) == 40, "source commit"); return s[:9] }
func main() {
	defer func() {
		if err := recover(); err != nil {
			fmt.Fprintln(os.Stderr, "publication refused", err)
			os.Exit(1)
		}
	}()
	need(len(os.Args) >= 2, "expected root, bootstrap, bundle or export")
	args := os.Args[2:]
	switch os.Args[1] {
	case "bundle":
		fmt.Println(update.Bundle)
	case "root-plan", "root-sign", "root-join":
		ceremony(os.Args[1], args)
	case "root":
		root(args)
	case "rotate":
		need(len(args) == 2, "rotate TRUSTED_FLOOR NEXT_ROOT")
		var f update.Floor
		decode(read(args[0], 3<<20), &f)
		trusted, e := trustedmetadata.New(f.Root)
		check(e)
		f.Root = read(args[1], 1<<20)
		r, e := trusted.UpdateRoot(f.Root)
		check(e)
		need(r.Signed.Roles["root"].Threshold >= 2, "weak root")
		check(json.NewEncoder(os.Stdout).Encode(f))
	case "bootstrap":
		need(len(args) == 1, "bootstrap TRUSTED_ROOT")
		b := read(args[0], 1<<20)
		t, e := trustedmetadata.New(b)
		check(e)
		need(t.Root.Signed.Roles["root"].Threshold >= 2, "weak root")
		check(json.NewEncoder(os.Stdout).Encode(update.Floor{Root: b}))
	case "renew":
		renew(args)
	case "export":
		export(args)
	default:
		panic("unknown operation")
	}
}

// Only a protected, current approval pin may authorize a renewal.
// Output is a private atomic delta; publication remains a separate gate.
func renew(args []string) {
	need(len(args) == 4, "renew APPROVED_FEED FLOOR_SHA256 TIMESTAMP_KEY NEW_DELTA")
	raw := read(filepath.Join(args[0], "floor.json"), 3<<20)
	need(hash(raw) == args[1], "approval changed")
	var f update.Floor
	decode(raw, &f)
	b, next, err := update.TimestampDelta(context.Background(), args[0], f, key(args[2]))
	check(err)
	out := args[3]
	_, err = os.Lstat(out)
	need(os.IsNotExist(err), "output exists")
	tmp, err := os.MkdirTemp(filepath.Dir(out), ".renew-")
	check(err)
	defer os.RemoveAll(tmp)
	check(os.Mkdir(filepath.Join(tmp, "metadata"), 0700))
	floor, err := json.Marshal(next)
	check(err)
	check(os.WriteFile(filepath.Join(tmp, "floor.json"), floor, 0600))
	check(os.WriteFile(filepath.Join(tmp, "metadata", "timestamp.json"), b, 0600))
	check(os.Rename(tmp, out))
}
