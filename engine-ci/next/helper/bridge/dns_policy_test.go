package bridge

import "testing"

func TestDNSLease(t *testing.T) {
	a := administration{Current: profile{ID: "a", NodeID: "node"}}
	file := leasePath(t.TempDir()+"/socket", a)
	old, _ := readLease(file)
	lease, _ := dnsTransition(old, true, "external")
	if lease.Desired || !lease.Previous {
		t.Fatal(lease)
	}
	if _, e := dnsTransition(lease, true, "automatic"); e != "drift" {
		t.Fatal("overwrote CLI")
	}
	lease.Pending = true
	if saveLease(file, lease) != nil {
		t.Fatal("journal")
	}
	reboot, err := readLease(file)
	if err != nil || reboot != lease {
		t.Fatal(reboot)
	}
	if _, e := dnsTransition(reboot, false, "managed"); e != "drift" {
		t.Fatal("replayed pending")
	}
	released, e := dnsTransition(reboot, false, "released")
	if e != "" || released.Pending || released.Desired {
		t.Fatal(released)
	}
	a.Current.ID = "b"
	if leasePath(file, a) == file {
		t.Fatal("scope")
	}
}

func TestSplitAndInterruptedRestore(t *testing.T) {
	r := resolverReport{MagicDNS: true}
	if !splitEligible(r) {
		t.Fatal("missing scoped policy")
	}
	r.Global = []string{"9.9.9.9"}
	if splitEligible(r) {
		t.Fatal("global override")
	}
	r.Global = nil
	r.Split = map[string][]string{".": {"10.0.0.1"}}
	if splitEligible(r) {
		t.Fatal("root suffix")
	}
	old := dnsLease{Policy: "automatic", Pending: true, Previous: false, Desired: false}
	if _, reason := dnsTransition(old, true, "settle"); reason != "drift" {
		t.Fatal("unverified restore")
	}
	settled, reason := dnsTransition(old, false, "settle")
	if reason != "" || settled.Pending || settled.Desired {
		t.Fatal(settled)
	}
	if _, reason := dnsTransition(settled, false, "settle"); reason != "drift" {
		t.Fatal("duplicate acknowledgment")
	}
}
