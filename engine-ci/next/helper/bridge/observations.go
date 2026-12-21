package bridge

import (
	"context"
	"net/netip"
	"os"
	"os/exec"
	"runtime"
	"strconv"
	"strings"
	"tailbridge/status/androiddns"
	"time"
)

type networkObservation struct {
	InterfaceUp, Forward4, Forward6 *bool
	Route4, Route6                  string
}

func routeDevice(raw string) string {
	f := strings.Fields(raw)
	for i := 0; i+1 < len(f); i++ {
		if f[i] != "dev" {
			continue
		}
		name := f[i+1]
		if len(name) > 15 || strings.Trim(name, "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_-.") != "" {
			return ""
		}
		return name
	}
	return ""
}

func observeNetwork() networkObservation {
	var o networkObservation
	if runtime.GOOS != "android" {
		return o
	}
	read := func(path string) *bool {
		b, e := os.ReadFile(path)
		if e != nil {
			return nil
		}
		v, e := strconv.ParseUint(strings.TrimSpace(string(b)), 0, 32)
		if e != nil {
			return nil
		}
		up := v&1 != 0
		return &up
	}
	o.InterfaceUp = read("/sys/class/net/tailscale0/flags")
	o.Forward4 = read("/proc/sys/net/ipv4/ip_forward")
	o.Forward6 = read("/proc/sys/net/ipv6/conf/all/forwarding")
	for _, family := range []bool{false, true} {
		flag, dst := "-4", "1.1.1.1"
		if family {
			flag, dst = "-6", "2606:4700:4700::1111"
		}
		ctx, cancel := context.WithTimeout(context.Background(), time.Second)
		b, e := exec.CommandContext(ctx, "/system/bin/ip", flag, "route", "get", dst).Output()
		cancel()
		if e == nil {
			if family {
				o.Route6 = routeDevice(string(b))
			} else {
				o.Route4 = routeDevice(string(b))
			}
		}
	}
	return o
}

func conflicts(p netip.Prefix, others []netip.Prefix) bool {
	for _, q := range others {
		if p.Overlaps(q) {
			return true
		}
	}
	for _, s := range []string{"0.0.0.0/8", "127.0.0.0/8", "169.254.0.0/16", "100.64.0.0/10", "224.0.0.0/4", "240.0.0.0/4", "::/128", "::1/128", "fe80::/10", "ff00::/8", "fd7a:115c:a1e0::/48", "::ffff:0:0/96"} {
		if p.Overlaps(netip.MustParsePrefix(s)) {
			return true
		}
	}
	return false
}

// A root route sample does not establish the per-UID or VPN path.
func observeDNS(r *resolverReport) {
	r.Legacy4 = androiddns.Legacy(false)
	r.Legacy6 = androiddns.Legacy(true)
	if runtime.GOOS != "android" {
		return
	}
	ctx, cancel := context.WithTimeout(context.Background(), time.Second)
	defer cancel()
	if out, e := exec.CommandContext(ctx, "/system/bin/ip", "-4", "route", "get", "100.100.100.100").Output(); e == nil {
		r.ServiceRoute = routeDevice(string(out))
	}
}
