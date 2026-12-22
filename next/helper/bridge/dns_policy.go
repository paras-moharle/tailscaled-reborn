package bridge

import (
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
)

// Only CorpDNS belongs to the profile. Never record or change another app's state.
type dnsLease struct {
	Policy                     string
	Previous, Desired, Pending bool
}

func leasePath(path string, a administration) string {
	id, _ := json.Marshal([]string{a.Current.ID, a.Current.NodeID, a.Server})
	return filepath.Join(filepath.Dir(path), fmt.Sprintf("dns-%x.json", sha256.Sum256(id)))
}
func readLease(file string) (dnsLease, error) {
	var l dnsLease
	raw, e := os.ReadFile(file)
	if errors.Is(e, os.ErrNotExist) {
		return dnsLease{Policy: "automatic"}, nil
	}
	if e != nil || json.Unmarshal(raw, &l) != nil {
		return l, errUnsafe
	}
	switch l.Policy {
	case "external", "managed", "split", "automatic", "released":
		return l, nil
	}
	return l, errUnsafe
}
func saveLease(file string, l dnsLease) error {
	dir := filepath.Dir(file)
	f, e := os.CreateTemp(dir, ".dns-")
	if e != nil {
		return e
	}
	defer os.Remove(f.Name())
	e = json.NewEncoder(f).Encode(l)
	if e == nil {
		e = f.Sync()
	}
	if err := f.Close(); e == nil {
		e = err
	}
	if e != nil {
		return e
	}
	if e = os.Rename(f.Name(), file); e != nil {
		return e
	}
	d, e := os.Open(dir)
	if e != nil {
		return e
	}
	defer d.Close()
	return d.Sync()
}
func dnsTransition(old dnsLease, live bool, target string) (dnsLease, string) {
	previous := old.Previous
	if old.Policy == "automatic" || old.Policy == "released" {
		previous = live
	}
	if target == "released" {
		return dnsLease{Policy: target, Previous: live, Desired: live}, ""
	}
	if target == "settle" {
		// Complete only an acknowledged state, never replay the mutation.
		if !old.Pending || live != old.Desired || old.Policy == "unknown" {
			return old, "drift"
		}
		old.Pending = false
		return old, ""
	}
	if old.Pending || (old.Policy != "automatic" && old.Policy != "released" && old.Desired != live) {
		return old, "drift"
	}
	switch target {
	case "automatic":
		return dnsLease{Policy: target, Previous: previous, Desired: previous}, ""
	case "external", "split", "managed":
		return dnsLease{Policy: target, Previous: previous, Desired: target != "external"}, ""
	}
	return old, "invalid"
}

// Refuse a catch-all resolver when the user requested scoped DNS.
func splitEligible(r resolverReport) bool {
	if len(r.Global) > 0 || (!r.MagicDNS && len(r.Split) == 0) {
		return false
	}
	for suffix := range r.Split {
		if suffix == "" || suffix == "." {
			return false
		}
	}
	return true
}
func setDNSPolicy(path string, a administration, target string) string {
	if a.Flags.DNS == nil || a.Current.ID == "" || a.Current.NodeID == "" {
		return "unavailable"
	}
	if target == "split" {
		r, e := readResolverPolicy(path, "", false)
		if e != nil || r.Node != a.Current.NodeID || !splitEligible(r) {
			return "unavailable"
		}
	}
	l, reason := dnsTransition(a.LocalDNS, *a.Flags.DNS, target)
	if reason != "" {
		return reason
	}
	current, e := adminRead(path)
	if e != nil || current.Revision != a.Revision {
		return "stale"
	}
	file := leasePath(path, a)
	if l.Desired != *a.Flags.DNS {
		l.Pending = true
		if saveLease(file, l) != nil {
			return "storage"
		}
		if adminWrite(path, "PATCH", "prefs", prefEdit{CorpDNS: l.Desired, CorpDNSSet: true}, 200) != nil {
			return "unconfirmed"
		}
	}
	b, e := adminRead(path)
	if e != nil || b.Current != a.Current || b.Server != a.Server || b.Flags.DNS == nil || *b.Flags.DNS != l.Desired {
		return "unconfirmed"
	}
	l.Pending = false
	if saveLease(file, l) != nil {
		return "unconfirmed"
	}
	verified, e := readLease(file)
	if e != nil || verified != l {
		return "unconfirmed"
	}
	return ""
}
