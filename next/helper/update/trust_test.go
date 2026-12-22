package update

import (
	"bytes"
	"context"
	"crypto"
	"crypto/ed25519"
	"crypto/rand"

	"testing"
	"time"

	"github.com/sigstore/sigstore/pkg/signature"
	m "github.com/theupdateframework/go-tuf/v2/metadata"
)

type fixture struct {
	root *m.Metadata[m.RootType]
	keys []signature.Signer
	repo map[string][]byte
}

func must(t testing.TB, e error) {
	t.Helper()
	if e != nil {
		t.Fatal(e)
	}
}
func signed[T m.Roles](t testing.TB, v *m.Metadata[T], keys ...signature.Signer) []byte {
	t.Helper()
	for _, k := range keys {
		_, e := v.Sign(k)
		must(t, e)
	}
	b, e := v.ToBytes(false)
	must(t, e)
	return b
}
func newFixture(t testing.TB) *fixture {
	f := &fixture{root: m.Root(time.Now().Add(time.Hour)), repo: map[string][]byte{}}
	for _, role := range []string{"root", "root", "root", "timestamp", "snapshot", "targets"} {
		pub, priv, e := ed25519.GenerateKey(rand.Reader)
		must(t, e)
		key, e := m.KeyFromPublicKey(pub)
		must(t, e)
		must(t, f.root.Signed.AddKey(key, role))
		signer, e := signature.LoadSigner(priv, crypto.Hash(0))
		must(t, e)
		f.keys = append(f.keys, signer)
	}
	f.root.Signed.Roles["root"].Threshold = 2
	return f
}
func (f *fixture) read(_ context.Context, path string, n int64) ([]byte, error) {
	data, ok := f.repo[path]
	if !ok {
		return nil, missing
	}
	return bounded(bytes.NewReader(data), n)
}
func (f *fixture) publish(t testing.TB, v int64, p Policy, expires time.Time, body []byte) {
	repo, e := encodeRelease(RoleSigners{f.keys[5], f.keys[4], f.keys[3]}, v, p, expires, body)
	must(t, e)
	for k, b := range repo {
		f.repo[k] = b
	}
}
func TestTrust(t *testing.T) {
	ctx := context.Background()
	f := newFixture(t)
	root := signed(t, f.root, f.keys[:2]...)
	p := Policy{"1.104.7", 11, "android-arm64", "reborn-v1", "tailscaled-reborn", 1}
	exp := time.Now().Add(time.Hour)
	body := []byte("inert fixture, never executed, intentionally not a valid binary. data")
	f.publish(t, 1, p, exp, body)
	init := Floor{Root: root}
	c, e := refresh(ctx, f.read, init)
	must(t, e)
	data, e := c.download(ctx, f.read)
	must(t, e)
	if !bytes.Equal(body, data) || android(data) {
		t.Fatal("payload mismatch")
	}
	_, e = refresh(ctx, f.read, c.Floor)
	must(t, e)
	for k, original := range f.repo {
		f.repo[k] = append([]byte("X"), original[1:]...)
		_, e := refresh(ctx, f.read, init)
		if k[:7] == "targets" {
			_, e = c.download(ctx, f.read)
		}
		if e == nil {
			t.Fatal("accepted altered", k)
		}
		f.repo[k] = original
	}
	other := newFixture(t)
	if _, e = refresh(ctx, f.read, Floor{Root: signed(t, other.root, other.keys[:2]...)}); e == nil {
		t.Fatal("foreign publisher")
	}
	for _, bad := range []Policy{{"1.98.99", 12, p.ABI, p.Schema, p.Product, 1}, {"1.104.8", 11, p.ABI, p.Schema, p.Product, 1}, {"1.0104.8", 12, p.ABI, p.Schema, p.Product, 1}, {"1.104.7", 10, p.ABI, p.Schema, p.Product, 1}, {"1.104.7", 12, "x86", p.Schema, p.Product, 1}, {"1.104.7", 12, p.ABI, "other", p.Product, 1}, {"1.104.7", 12, p.ABI, p.Schema, p.Product, 2}} {
		f.publish(t, 2, bad, exp, body)
		if _, e = refresh(ctx, f.read, c.Floor); e == nil {
			t.Fatal("bad policy")
		}
	}
	f.publish(t, 2, p, time.Now().Add(-time.Hour), body)
	if _, e = refresh(ctx, f.read, c.Floor); failure(e) != "expired" {
		t.Fatal("expired", e)
	}
	p.Revision++
	f.publish(t, 3, p, exp, body)
	latest, e := refresh(ctx, f.read, c.Floor)
	must(t, e)
	f.publish(t, 1, p, exp, body)
	if _, e = refresh(ctx, f.read, latest.Floor); e == nil {
		t.Fatal("metadata rollback")
	}
}
func TestRotation(t *testing.T) {
	old, n := newFixture(t), newFixture(t)
	base := Floor{Root: signed(t, old.root, old.keys[:2]...)}
	n.root.Signed.Version = 2
	n.publish(t, 2, Policy{"1.104.7", 2, "android-arm64", "reborn-v1", "tailscaled-reborn", 1}, time.Now().Add(time.Hour), bytes.Repeat([]byte("x"), 100))
	for _, keys := range [][]signature.Signer{n.keys[:2], old.keys[:2], {old.keys[0], n.keys[0], n.keys[1]}, {old.keys[0], old.keys[1], n.keys[0], n.keys[1]}} {
		n.root.Signatures = nil
		n.repo["metadata/2.root.json"] = signed(t, n.root, keys...)
		got, e := refresh(context.Background(), n.read, base)
		if (e == nil) != (len(keys) == 4) {
			t.Fatalf("rotation %d: %v", len(keys), e)
		}
		if e == nil {
			_, e = refresh(context.Background(), n.read, got.Floor)
			must(t, e)
		}
	}
}
func TestUnique(t *testing.T) {
	for _, s := range []string{`{"x":1,"\u0078":2}`, `{"x":{"y":1,"y":2}}`, "{}{}", "{"} {
		if unique([]byte(s)) {
			t.Fatal(s)
		}
	}
}

func TestControllerCheckAndFailure(t *testing.T) {
	f := newFixture(t)
	base := signed(t, f.root, f.keys[:2]...)
	s, j, _ := fixtureStore(t)
	qualifiedFeed(t, f, s, &j)
	must(t, atomic(s.bin("root.json"), base, 0600))
	must(t, s.run(context.Background(), "check", f.read))
	state, e := s.load()
	must(t, e)
	if state.Trust.Revision != 44 || state.Active != j.Active {
		t.Fatal("check mutated runtime or lost floor")
	}
	if s.run(context.Background(), "run", f.read) == nil {
		t.Fatal("non-ELF accepted")
	}
	must(t, verify(s.live(), j.Active))
	must(t, verify(s.path(j.Previous), j.Previous))
}
