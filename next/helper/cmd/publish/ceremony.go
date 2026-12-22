package main

import (
	"bytes"
	"encoding/json"
	"io"
	"os"
	"slices"
	"time"

	m "github.com/theupdateframework/go-tuf/v2/metadata"
)

// A signer reconstructs the proposal from independently checked public keys,
// the trusted predecessor and an explicit UTC expiry. No private keys travel.
func ceremony(op string, args []string) {
	need(len(args) >= 3, "expected PUBLIC_DIR PREVIOUS_OR_DASH EXPIRY_UTC")
	expiry, err := time.Parse(time.RFC3339, args[2])
	check(err)
	now := time.Now().UTC()
	need(expiry.After(now) && !expiry.After(now.Add(366*24*time.Hour)) && expiry.UTC().Format(time.RFC3339) == args[2], "invalid expiry")
	r, old := proposal(args[0], args[1], expiry)
	unsigned, err := r.ToBytes(false)
	check(err)
	if op == "root-plan" {
		need(len(args) == 4, "expected OUT")
		writeNew(args[3], unsigned)
		return
	}
	need(len(args) >= 5 && hash(unsigned) == args[3], "proposal approval mismatch")
	allowed := func(id string) bool {
		return slices.Contains(r.Signed.Roles[m.ROOT].KeyIDs, id) || (old != nil && slices.Contains(old.Root.Signed.Roles[m.ROOT].KeyIDs, id))
	}
	if op == "root-sign" {
		need(len(args) == 5, "expected SHA256 SIGNATURE_OUT and PKCS8 on stdin")
		raw, e := io.ReadAll(io.LimitReader(os.Stdin, 4097))
		check(e)
		defer clear(raw)
		need(len(raw) <= 4096, "oversize key")
		sig, e := r.Sign(signer(raw))
		check(e)
		need(allowed(sig.KeyID), "not a root signer")
		encoded, e := json.Marshal(sig)
		check(e)
		writeNew(args[4], encoded)
		return
	}
	need(len(args) >= 7 && len(args) <= 11, "expected SHA256 OUT and two to six signatures")
	seen := map[string]bool{}
	for _, p := range args[5:] {
		var sig m.Signature
		b := read(p, 4096)
		decode(b, &sig)
		canonical, e := json.Marshal(sig)
		check(e)
		need(bytes.Equal(b, canonical) && allowed(sig.KeyID) && !seen[sig.KeyID], "invalid or duplicate signer")
		seen[sig.KeyID] = true
		r.Signatures = append(r.Signatures, sig)
	}
	finalize(r, old, args[4])
}
