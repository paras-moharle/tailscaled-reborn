package bridge

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/netip"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"time"

	"golang.org/x/sys/unix"
)

// No host TCP listener. Only the daemon's filtered WireGuard receive path
// dispatches this port. Android owns the authenticated endpoint throughout.
const adbPolicy = "/data/adb/tailscale/adb-tailnet-v1"
const adbPort = 5555

type adbGrant struct{ Scope, Boot, Token string }
type adbView struct {
	Cleanup, Prepare                          bool
	Contract                                  int
	Configured, Enabled, Persistent, Eligible bool
	Reason, Command, Scope                    string
}

func adbScope(s Snapshot) string {
	if s.BackendState != "Running" || s.TUN == nil || !*s.TUN || s.CurrentTailnet == nil || s.CurrentTailnet.StableID == "" || s.Self == nil || s.Self.Expired || s.Self.ID == "" || s.Self.UserID <= 0 {
		return ""
	}
	return fmt.Sprintf("%x", sha256.Sum256([]byte(fmt.Sprintf("%q/%q/%d", s.CurrentTailnet.StableID, s.Self.ID, s.Self.UserID))))
}
func (g adbGrant) allows(scope, boot string) bool {
	return scope != "" && scope == g.Scope && boot != "" && (g.Boot == boot || g.Boot == "persistent") && len(g.Token) == 32
}
func adbRead(file string) (g adbGrant) {
	data, e := os.ReadFile(file)
	if e != nil || json.Unmarshal(data, &g) != nil {
		return adbGrant{}
	}
	return
}
func adbWrite(path string, g adbGrant) error {
	dir := filepath.Dir(path)
	d, e := os.Open(dir)
	if e != nil {
		return e
	}
	defer d.Close()
	if g.Token == "" {
		if e = os.Remove(path); e != nil && !os.IsNotExist(e) {
			return e
		}
	} else {
		f, e := os.CreateTemp(dir, ".adb-policy-")
		if e != nil {
			return e
		}
		defer os.Remove(f.Name())
		e = json.NewEncoder(f).Encode(g)
		if e == nil {
			e = f.Sync()
		}
		ce := f.Close()
		if e != nil {
			return e
		}
		if ce != nil {
			return ce
		}
		if e = os.Rename(f.Name(), path); e != nil {
			return e
		}
	}
	return d.Sync()
}
func adbBoot() string {
	b, _ := os.ReadFile("/proc/sys/kernel/random/boot_id")
	return strings.TrimSpace(string(b))
}

func adbSecure(p map[string]string) bool {
	if p["ro.adb.secure"] != "1" || p["ro.debuggable"] != "0" || p["init.svc.adbd"] != "running" || !strings.HasPrefix(p[adbKey], adbAddress) {
		return false
	}
	for _, k := range []string{"service.adb.tcp.port", "persist.adb.tcp.port", "service.adb.tls.port"} {
		switch p[k] {
		case "", "0", "-1":
		default:
			return false
		}
	}
	return true
}
func adbEndpoint() (*net.UnixConn, string) {
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	p := adbProperties()
	if !matchesLocal(p, adbRead(adbMarker)) {
		return nil, "Private endpoint unavailable. Disable conflicting network debugging yourself. USB debugging must be authorized in Android."
	}
	c, e := (&net.Dialer{}).DialContext(ctx, "unix", "@"+strings.TrimPrefix(p[adbKey], "localabstract:"))
	if e != nil {
		return nil, "Android local ADB endpoint unavailable"
	}
	u := c.(*net.UnixConn)
	fd, e := u.SyscallConn()
	ok := false
	if e == nil {
		e = fd.Control(func(n uintptr) {
			cred, err := unix.GetsockoptUcred(int(n), unix.SOL_SOCKET, unix.SO_PEERCRED)
			if err != nil || (cred.Uid != 0 && cred.Uid != 2000) {
				return
			}
			path, err := os.Readlink(fmt.Sprintf("/proc/%d/exe", cred.Pid))
			ok = err == nil && noADBListeners(cred.Pid) && (path == "/apex/com.android.adbd/bin/adbd" || path == "/system/bin/adbd")
		})
	}
	if e != nil || !ok {
		u.Close()
		return nil, "Cannot verify Android daemon identity"
	}
	return u, ""
}
func adbControl(op, expected string, out io.Writer) error {
	if runtime.GOOS != "android" || os.Geteuid() != 0 {
		return errUnsafe
	}
	release, e := acquire(socket, "adb-control", false)
	if e != nil {
		return e
	}
	defer release()
	v := adbView{Contract: 1}
	report := func(reason string) error { v.Reason = reason; return json.NewEncoder(out).Encode(v) }
	if op == "off" {
		if e = adbWrite(adbPolicy, adbGrant{}); e != nil || adbRead(adbPolicy).Token != "" {
			return errUnsafe
		}
		if !releaseLocal(adbBoot()) {
			v.Cleanup = true
			return report("Grant revoked. Local property cleanup incomplete. Retry disable.")
		}
		return report("Grant revoked. Local socket closes on Android daemon restart.")
	}
	g := adbRead(adbPolicy)
	boot := adbBoot()
	v.Configured = g.Token != "" && (g.Boot == "persistent" || g.Boot == boot)
	v.Cleanup = adbRead(adbMarker).Token != ""
	if op == "restore" && !v.Configured && boot != "" && g.Token != "" {
		return adbWrite(adbPolicy, adbGrant{})
	}
	v.Persistent = v.Configured && g.Boot == "persistent"
	unlock, e := acquire(socket, "lifecycle", op == "status")
	if e != nil {
		return report("Service busy. Refresh after the transition.")
	}
	defer unlock()
	// The active daemon must be the same integrated generation as this CLI.
	owner, _ := os.ReadFile("/data/adb/tailscale/daemon.owner")
	var pid int
	fmt.Sscan(string(owner), &pid)
	live, le := os.Stat(fmt.Sprintf("/proc/%d/exe", pid))
	self, se := os.Stat("/proc/self/exe")
	if pid < 2 || le != nil || se != nil || !os.SameFile(live, self) {
		return report("No matching running engine. Start the service or check its generation.")
	}
	s, e := ReadStatus(socket)
	scope := adbScope(s)
	if e != nil || scope == "" || boot == "" {
		return report("Connect the rooted native tunnel and refresh.")
	}
	if v.Configured && !g.allows(scope, boot) {
		return report("Policy belongs to another identity. Disable it before switching scope.")
	}
	var ip netip.Addr
	for _, a := range s.TailscaleIPs {
		if x, err := netip.ParseAddr(a); err == nil && x.IsGlobalUnicast() {
			ip = x
			if x.Is4() {
				break
			}
		}
	}
	if !ip.IsValid() {
		return report("No tailnet address")
	}
	if op == "restore" && (!v.Persistent || adbRead(adbMarker).Boot == boot || adbRead(adbPolicy+".attempt").Boot == boot) {
		return report("No recovery requested")
	}
	if op != "status" && op != "restore" && (expected != scope || (op != "boot" && op != "session")) {
		return errUnsafe
	}
	c, reason := adbEndpoint()
	if c == nil {
		if !canPrepare(adbProperties()) || !supportsPrivateSocket() {
			return report(reason + " Setup requires Android 12+, secure USB debugging and compatible AOSP adbd.")
		}
		v.Prepare = true
		if op != "status" {
			if op == "restore" && adbWrite(adbPolicy+".attempt", adbGrant{Boot: boot, Token: g.Token}) != nil {
				return errUnsafe
			}
			if !prepareLocal(boot, scope) {
				v.Cleanup = adbRead(adbMarker).Token != ""
				return report("Private socket setup failed. Check USB debugging and OEM property access.")
			}
			v.Cleanup = true
			v.Prepare = false
		}
	} else {
		c.Close()
	}
	if !v.Prepare && (op != "status" || v.Configured) && !verifyChallenge() {
		if op != "status" && !v.Configured {
			releaseLocal(boot)
		}
		v.Cleanup = adbRead(adbMarker).Token != ""
		return report("Android authorization challenge unavailable. Disable and check device security.")
	}
	v.Eligible = true
	v.Scope = scope
	if op != "status" && op != "restore" {
		latest, err := ReadStatus(socket)
		if err != nil || adbScope(latest) != scope {
			return report("Account changed. Refresh before enabling.")
		}
		g = adbGrant{scope, boot, fmt.Sprintf("%x", randomADBToken())}
		if op == "boot" {
			g.Boot = "persistent"
		}
		if adbWrite(adbPolicy, g) != nil || adbRead(adbPolicy) != g {
			return errUnsafe
		}
		v.Configured = true
		v.Persistent = op == "boot"
	}
	if v.Prepare {
		return report("An Android daemon restart is required to create a local-only socket.")
	}
	if !g.allows(scope, boot) {
		return report("Ready to enable for this tailnet")
	}
	v.Enabled = true
	v.Command = "adb connect " + netip.AddrPortFrom(ip, adbPort).String()
	return report("Tailnet route enabled. Client authorization and remote reachability unverified.")
}
func randomADBToken() (b [16]byte) { rand.Read(b[:]); return }

func ADBIntercept(port uint16) bool {
	if port != adbPort || runtime.GOOS != "android" {
		return false
	}
	_, err := os.Stat(adbPolicy)
	return err == nil
}
func adbPeer(s Snapshot, src, dst netip.Addr) bool {
	own := false
	for _, a := range s.TailscaleIPs {
		if a == dst.String() {
			own = true
		}
	}
	if !own || adbScope(s) == "" {
		return false
	}
	for _, p := range s.Peer {
		if !p.Expired && p.ID != "" && p.UserID == s.Self.UserID {
			for _, a := range p.TailscaleIPs {
				if a == src.String() {
					return true
				}
			}
		}
	}
	return false
}

var adbSlots = make(chan struct{}, 2)

func ADBRelay(c net.Conn, src, dst netip.Addr) {
	defer c.Close()
	select {
	case adbSlots <- struct{}{}:
		defer func() { <-adbSlots }()
	default:
		return
	}
	g := adbRead(adbPolicy)
	boot := adbBoot()
	valid := func() bool {
		if g.Token == "" || adbRead(adbPolicy) != g {
			return false
		}
		s, e := ReadStatus(socket)
		return e == nil && g.allows(adbScope(s), boot) && adbPeer(s, src, dst) && adbRead(adbPolicy) == g
	}
	if !valid() {
		return
	}
	local, _ := adbEndpoint()
	if local == nil {
		return
	}
	defer local.Close()
	release, err := acquire(socket, "transfer", true)
	if err != nil {
		return
	}
	defer release()
	if !valid() {
		return
	}
	relayADB(c, local, func() bool { return adbRead(adbPolicy) == g }, func() bool {
		return valid() && matchesLocal(adbProperties(), adbRead(adbMarker))
	})
}

// Forward only CNXN until Android itself challenges the host with AUTH TOKEN.
// Refuse unauthenticated CNXN successes. Never persist keys or authorize a host.
func adbChallenge(remote, local net.Conn) bool {
	var h [24]byte
	remote.SetDeadline(time.Now().Add(8 * time.Second))
	local.SetDeadline(time.Now().Add(8 * time.Second))
	if _, e := io.ReadFull(remote, h[:]); e != nil || string(h[:4]) != "CNXN" {
		return false
	}
	n := binary.LittleEndian.Uint32(h[12:])
	if n > 4096 {
		return false
	}
	if _, e := local.Write(h[:]); e != nil {
		return false
	}
	if _, e := io.CopyN(local, remote, int64(n)); e != nil {
		return false
	}
	if _, e := io.ReadFull(local, h[:]); e != nil || !authToken(h) {
		return false
	}
	if _, e := remote.Write(h[:]); e != nil {
		return false
	}
	remote.SetDeadline(time.Time{})
	local.SetDeadline(time.Time{})
	return true
}
func relayADB(remote, local net.Conn, current, valid func() bool) {
	defer remote.Close()
	defer local.Close()
	done := make(chan struct{}, 2)
	go func() {
		if adbChallenge(remote, local) && current() {
			go func() { io.Copy(local, remote); done <- struct{}{} }()
			io.Copy(remote, local)
		}
		done <- struct{}{}
	}()
	tick := time.NewTicker(250 * time.Millisecond)
	defer tick.Stop()
	verified := make(chan bool, 1)
	testing := false
	checks := time.NewTicker(5 * time.Second)
	defer checks.Stop()
	for {
		select {
		case <-done:
			return
		case <-tick.C:
			if !current() {
				return
			}
		case <-checks.C:
			if !testing {
				testing = true
				go func() { verified <- valid() }()
			}
		case ok := <-verified:
			testing = false
			if !ok {
				return
			}
		}
	}
}

// Ask for a challenge only. Never supply a key or approve a computer.
func verifyChallenge() bool {
	c, _ := adbEndpoint()
	if c == nil {
		return false
	}
	defer c.Close()
	c.SetDeadline(time.Now().Add(time.Second))
	return probeChallenge(c)
}
func authToken(h [24]byte) bool {
	return string(h[:4]) == "AUTH" && binary.LittleEndian.Uint32(h[4:]) == 1 && binary.LittleEndian.Uint32(h[12:]) == 20 && binary.LittleEndian.Uint32(h[20:]) == ^binary.LittleEndian.Uint32(h[:])
}
func probeChallenge(c io.ReadWriter) bool {
	var h [24]byte
	copy(h[:], "CNXN")
	put := binary.LittleEndian.PutUint32
	put(h[4:], 0x01000001)
	put(h[8:], 4096)
	banner := []byte("host::\x00")
	put(h[12:], uint32(len(banner)))
	var sum uint32
	for _, b := range banner {
		sum += uint32(b)
	}
	put(h[16:], sum)
	put(h[20:], ^binary.LittleEndian.Uint32(h[:]))
	if _, e := c.Write(append(h[:], banner...)); e != nil {
		return false
	}
	if _, e := io.ReadFull(c, h[:]); e != nil || !authToken(h) {
		return false
	}
	_, e := io.ReadFull(c, h[:20])
	return e == nil
}
