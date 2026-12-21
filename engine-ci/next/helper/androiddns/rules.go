// Package androiddns observes legacy redirects without claiming their ownership.
package androiddns

import (
	"context"
	"net"
	"os/exec"
	"runtime"
	"time"
)

// Probe the two exact historical selectors. Exit one can also mean an
// inaccessible table, so absence must never be used to prove safe takeover.
func Legacy(ipv6 bool) string {
	if runtime.GOOS != "android" {
		return "unknown"
	}
	binary, service := "/system/bin/iptables", "100.100.100.100"
	if ipv6 {
		binary, service = "/system/bin/ip6tables", "fd7a:115c:a1e0::53"
	}
	return inspect(service, func(args ...string) int {
		ctx, cancel := context.WithTimeout(context.Background(), time.Second)
		defer cancel()
		cmd := exec.CommandContext(ctx, binary, args...)
		if cmd.Run() == nil {
			return 0
		}
		if cmd.ProcessState == nil {
			return -1
		}
		return cmd.ProcessState.ExitCode()
	})
}
func inspect(service string, run func(...string) int) string {
	state := "not detected"
	for _, args := range [][]string{{"OUTPUT", "!", "-o", "tun+", "!", "-d", service}, {"PREROUTING", "!", "-i", "tun+"}} {
		check := append([]string{"-t", "nat", "-C"}, args...)
		switch run(append(check, "-p", "udp", "--dport", "53", "-j", "DNAT", "--to-destination", net.JoinHostPort(service, "53"))...) {
		case 0:
			return "matching redirect"
		case 1:
		default:
			state = "unknown"
		}
	}
	return state
}
