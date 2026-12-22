// Android policy planning. Run host tests only with the injected rule operations.
package osrouter

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"time"

	"github.com/tailscale/netlink"
	"golang.org/x/sys/unix"
	"tailscale.com/tsconst"
)

func physicalTable(output string) int {
	fields := strings.Fields(output)
	var device string
	var table int
	for i := 0; i+1 < len(fields); i++ {
		switch fields[i] {
		case "dev":
			device = fields[i+1]
		case "table":
			table, _ = strconv.Atoi(fields[i+1])
		}
	}
	// Do not guess a VPN's table, resolve named tables or reuse table 52.
	if table <= 0 || table == 52 || table >= 253 && table <= 255 {
		return 0
	}
	for _, prefix := range []string{"wlan", "rmnet", "ccmni", "eth", "v4-wlan", "v4-rmnet", "usb"} {
		if strings.HasPrefix(device, prefix) {
			return table
		}
	}
	return 0
}

// Route lookup only. No probe packet. Exclude the Android VPN protection bit.
func uplinkTable(family int) int {
	flag, dst := "-4", "1.1.1.1"
	if family == unix.AF_INET6 {
		flag, dst = "-6", "2606:4700:4700::1111"
	}
	ctx, cancel := context.WithTimeout(context.Background(), time.Second)
	defer cancel()
	out, e := exec.CommandContext(ctx, "/system/bin/ip", flag, "route", "get", dst, "mark", strconv.Itoa(tsconst.LinuxBypassMarkNum&tsconst.LinuxFwmarkMaskNum)).Output()
	if e != nil {
		return 0
	}
	return physicalTable(string(out))
}

func androidPolicy(family, base, table int) []netlink.Rule {
	rule := func(priority, table, mark int) netlink.Rule {
		x := netlink.NewRule()
		x.Family = family
		x.Priority = base + priority
		x.Table = table
		if mark != 0 {
			x.Mark = mark & tsconst.LinuxFwmarkMaskNum
			x.Mask = tsconst.LinuxFwmarkMaskNum
		}
		return *x
	}
	prefix := "100.64.0.0/10"
	if family == unix.AF_INET6 {
		prefix = "fd7a:115c:a1e0::/48"
	}
	peer := rule(7300, 52, 0)
	_, peer.Dst, _ = net.ParseCIDR(prefix)
	out := []netlink.Rule{peer, rule(7801, 254, tsconst.LinuxSubnetRouteMarkNum)}
	if table != 0 {
		out = append(out, rule(7802, table, tsconst.LinuxSubnetRouteMarkNum))
	}
	fallback := rule(7803, 52, tsconst.LinuxBypassMarkNum)
	fallback.Invert = true
	return append(out, fallback)
}

func sameAndroidRule(a, b netlink.Rule) bool {
	return a.Priority == b.Priority && a.Table == b.Table && a.Mark == b.Mark && a.Mask == b.Mask && a.Invert == b.Invert && a.Dst.String() == b.Dst.String() &&
		b.Src == nil && b.IifName == "" && b.OifName == "" && b.Tos == 0 && b.TunID == 0 && b.Dport == nil && b.Sport == nil && b.SuppressPrefixlen < 0 && b.SuppressIfgroup < 0 && b.Goto < 0 && b.Flow < 0 && (b.Type == 0 || b.Type == unix.RTN_UNICAST)
}

// Never adopt matching pre-existing rules. Only a successful add confers
// process-local ownership. A replaced or ambiguous slot is left untouched.
type androidRules map[int]netlink.Rule

func (owned androidRules) reconcile(live, want []netlink.Rule, add, del func(*netlink.Rule) error) error {
	var result error
	for priority, old := range owned {
		keep := false
		for _, w := range want {
			if sameAndroidRule(old, w) {
				keep = true
			}
		}
		count, index := 0, -1
		for i, v := range live {
			if v.Priority == priority && v.Table == old.Table {
				count++
				index = i
			}
		}
		if count != 1 || !sameAndroidRule(old, live[index]) {
			delete(owned, priority)
			continue
		}
		if keep {
			continue
		}
		if e := del(&old); e != nil {
			return e
		}
		delete(owned, priority)
		live[index].Priority = -1
	}
	for _, w := range want {
		exists, conflict := false, false
		for _, v := range live {
			if v.Priority != w.Priority {
				continue
			}
			if sameAndroidRule(w, v) {
				exists = true
			} else {
				conflict = true
			}
		}
		if conflict {
			result = errors.Join(result, fmt.Errorf("policy slot %d occupied", w.Priority))
			continue
		}
		if exists {
			continue
		}
		if e := add(&w); e != nil {
			return e
		}
		owned[w.Priority] = w
	}
	return result
}

type androidRouting struct {
	file, last  string
	prior       policyRecord
	uncertain   bool
	owned       map[int]androidRules
	advertising bool
	requested   bool
}

func (a *androidRouting) sync(family, base int, remove bool) error {
	if a.owned == nil {
		a.owned = map[int]androidRules{}
	}
	if a.owned[family] == nil {
		a.owned[family] = androidRules{}
	}
	live, e := netlink.RuleList(family)
	if e != nil {
		return e
	}
	if a.file == "" {
		if boot, e := os.ReadFile("/proc/sys/kernel/random/boot_id"); e == nil {
			a.openRecord("/data/adb/tailscale/run/policy.json", strings.TrimSpace(string(boot)))
		}
	}
	a.prior.reconcile(family, live)
	var want []netlink.Rule
	if !remove {
		want = androidPolicy(family, base, uplinkTable(family))
	}
	err := a.owned[family].reconcile(live, want, netlink.RuleAdd, netlink.RuleDel)
	// Failure to record evidence must not cause a running tunnel to drop.
	if e := a.checkpoint(); e != nil {
		a.last = ""
	}
	return err
}

func forwardingSwitches() (string, string) {
	read := func(p string) string { b, _ := os.ReadFile("/proc/sys/net/" + p); return strings.TrimSpace(string(b)) }
	return read("ipv4/ip_forward"), read("ipv6/conf/all/forwarding")
}
func requestForwarding(enable bool) error {
	mode := "disable"
	if enable {
		mode = "enable"
	}
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	out, e := exec.CommandContext(ctx, "/system/bin/ndc", "ipfwd", mode, "paras-tailscaled").Output()
	if e != nil || !strings.HasPrefix(strings.TrimSpace(string(out)), "200 ") {
		return errors.New("netd forwarding request unconfirmed")
	}
	return nil
}
func (a *androidRouting) forward(want bool, read func() (string, string), request func(bool) error) error {
	a.advertising = want
	if !want {
		if !a.requested {
			return nil
		}
		if err := request(false); err != nil {
			return err
		}
		a.requested = false
		a.uncertain = false
		return a.checkpoint()
	}
	v4, v6 := read()
	if v4 == "1" && v6 == "1" {
		return nil
	}
	if v4 != "0" || v6 != "0" {
		return errors.New("partial or unknown forwarding, preserving system configuration")
	}
	if a.uncertain {
		return errors.New("netd request uncertain, inspect forwarding")
	}
	a.uncertain = true
	if err := a.checkpoint(); err != nil {
		a.uncertain = false
		return err
	}
	if err := request(true); err != nil {
		return err
	}
	a.requested = true
	a.uncertain = false
	if err := a.checkpoint(); err != nil {
		return err
	}
	if x, y := read(); x != "1" || y != "1" {
		return errors.New("netd forwarding readback failed")
	}
	return nil
}

// A surviving rule can be identical to another application's replacement.
// A journal is evidence for diagnostics, never a deletion capability.
type policyRecord struct {
	Boot    string
	Rules   map[int]map[int]int
	Forward bool
	Review  bool
}

func (r *policyRecord) reconcile(family int, live []netlink.Rule) {
	for priority, table := range r.Rules[family] {
		present := false
		for _, v := range live {
			if v.Priority == priority && v.Table == table {
				present = true
				break
			}
		}
		if !present {
			delete(r.Rules[family], priority)
		}
	}
}
func (a *androidRouting) openRecord(file, boot string) {
	if a.file != "" || boot == "" {
		return
	}
	a.file = file
	a.prior = policyRecord{Boot: boot, Rules: map[int]map[int]int{}}
	raw, e := os.ReadFile(file)
	if e == nil {
		var old policyRecord
		if json.Unmarshal(raw, &old) != nil || old.Boot == "" {
			a.file = ""
			return
		}
		if old.Boot == boot {
			a.prior = old
		}
	} else if !os.IsNotExist(e) {
		a.file = ""
	}
}
func (a *androidRouting) checkpoint() error {
	if a.file == "" {
		return nil
	}
	r := policyRecord{Boot: a.prior.Boot, Rules: map[int]map[int]int{}, Forward: a.requested || a.prior.Forward || a.uncertain, Review: a.prior.Forward || a.uncertain}
	for family, rules := range a.prior.Rules {
		r.Rules[family] = map[int]int{}
		for priority, table := range rules {
			r.Rules[family][priority] = table
			r.Review = true
		}
	}
	for family, rules := range a.owned {
		if r.Rules[family] == nil {
			r.Rules[family] = map[int]int{}
		}
		for priority, rule := range rules {
			r.Rules[family][priority] = rule.Table
		}
	}
	data, e := json.Marshal(r)
	if e != nil || string(data) == a.last {
		return e
	}
	dir := filepath.Dir(a.file)
	f, e := os.CreateTemp(dir, ".policy-")
	if e != nil {
		return e
	}
	defer os.Remove(f.Name())
	if _, e = f.Write(data); e == nil {
		e = f.Sync()
	}
	if err := f.Close(); e == nil {
		e = err
	}
	if e != nil {
		return e
	}
	if e = os.Rename(f.Name(), a.file); e != nil {
		return e
	}
	d, e := os.Open(dir)
	if e != nil {
		return e
	}
	defer d.Close()
	if e = d.Sync(); e == nil {
		a.last = string(data)
	}
	return e
}
