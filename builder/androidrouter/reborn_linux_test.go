package osrouter

import (
	"github.com/tailscale/netlink"
	"golang.org/x/sys/unix"
	"testing"
)

func TestRebornOwnership(t *testing.T) {
	for raw, want := range map[string]int{"default dev wlan0 table 1003": 1003, "dev rmnet0 table 1011": 1011, "dev tun0 table 1001": 0, "dev wlan0 table 52": 0, "dev wlan0 table wlan0": 0, "unreachable": 0} {
		if physicalTable(raw) != want {
			t.Fatal(raw)
		}
	}
	for _, family := range []int{unix.AF_INET, unix.AF_INET6} {
		owned := androidRules{}
		plan := androidPolicy(family, 5200, 1003)
		if len(plan) != 4 || plan[2].Table != 1003 || plan[3].Mark & ^plan[3].Mask != 0 || (plan[0].Dst.IP.To4() == nil) != (family == unix.AF_INET6) {
			t.Fatal(plan)
		}
		adds, dels := 0, 0
		run := func(live, desired []netlink.Rule) error {
			return owned.reconcile(live, desired, func(*netlink.Rule) error { adds++; return nil }, func(r *netlink.Rule) error {
				if r.Priority == plan[0].Priority {
					t.Fatal("foreign rule")
				}
				dels++
				return nil
			})
		}
		if run(plan[:1], plan) != nil || adds != 3 {
			t.Fatal(owned)
		}
		if run(plan, plan) != nil || adds != 3 {
			t.Fatal("duplicate")
		}
		foreign := append([]netlink.Rule(nil), plan...)
		foreign[1].IifName = "tun0"
		if run(foreign, plan) == nil || dels != 0 {
			t.Fatal("foreign collision")
		}
		if run(append(foreign, foreign[2]), nil) != nil || dels != 1 {
			t.Fatal(dels)
		}
		if run(nil, androidPolicy(family, 5200, 0)) != nil || adds != 6 {
			t.Fatal("restore")
		}
	}
}

func TestForwardOwnership(t *testing.T) {
	a := androidRouting{}
	x, y := "1", "1"
	read := func() (string, string) { return x, y }
	calls := 0
	change := func(on bool) error {
		calls++
		x = "0"
		if on {
			x = "1"
		}
		y = x
		return nil
	}
	if a.forward(true, read, change) != nil || a.forward(false, read, change) != nil || calls != 0 {
		t.Fatal("preexisting")
	}
	x = "0"
	if a.forward(true, read, change) == nil || calls != 0 {
		t.Fatal("mixed")
	}
	y = "0"
	for _, want := range []bool{true, true, false, false} {
		if a.forward(want, read, change) != nil {
			t.Fatal(want)
		}
	}
	if calls != 2 || a.requested {
		t.Fatal(calls)
	}
}

func TestCrashJournalNeverAdopts(t *testing.T) {
	file := t.TempDir() + "/policy.json"
	family := unix.AF_INET
	rule := androidPolicy(family, 5200, 1003)[0]
	a := androidRouting{owned: map[int]androidRules{family: {rule.Priority: rule}}, requested: true}
	a.openRecord(file, "boot1")
	if e := a.checkpoint(); e != nil {
		t.Fatal(e)
	}
	b := androidRouting{}
	b.openRecord(file, "boot1")
	b.prior.reconcile(family, []netlink.Rule{rule})
	if b.prior.Rules[family][rule.Priority] != 52 || !b.prior.Forward || b.requested || len(b.owned) != 0 {
		t.Fatal("adopted prior owner")
	}
	if e := b.forward(false, forwardingSwitches, func(bool) error { t.Fatal("foreign release"); return nil }); e != nil {
		t.Fatal(e)
	}
	b.prior.reconcile(family, nil)
	if len(b.prior.Rules[family]) != 0 {
		t.Fatal("missing rule retained")
	}
	c := androidRouting{}
	c.openRecord(file, "boot2")
	if c.prior.Forward || len(c.prior.Rules) > 0 {
		t.Fatal("old boot accepted")
	}
}
