package bridge

import (
	"encoding/binary"
	"encoding/json"
	"io"
	"net"
	"net/netip"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func TestADBPeerBoundary(t *testing.T) {
	var s Snapshot
	if e := json.Unmarshal([]byte(`{"BackendState":"Running","TUN":true,"CurrentTailnet":{"StableID":"tail"},"Self":{"ID":"self","UserID":1},"TailscaleIPs":["100.65.1.1","fd7a:115c:a1e0::1"],"Peer":{"pc":{"ID":"pc","UserID":1,"TailscaleIPs":["100.65.1.2","fd7a:115c:a1e0::2"]}}}`), &s); e != nil {
		t.Fatal(e)
	}
	ok := func(src, dst string) bool { return adbPeer(s, netip.MustParseAddr(src), netip.MustParseAddr(dst)) }
	if !ok("100.65.1.2", "100.65.1.1") || !ok("fd7a:115c:a1e0::2", "fd7a:115c:a1e0::1") {
		t.Fatal("missing peer")
	}
	for _, addr := range []string{"192.168.1.2", "192.168.43.2", "10.0.0.3", "2001:db8::3", "100.65.1.3", "fe80::1"} {
		if ok(addr, "100.65.1.1") || ok("100.65.1.2", addr) {
			t.Fatal(addr)
		}
	}
	original := adbScope(s)
	s.Self.UserID++
	if original == adbScope(s) || ok("100.65.1.2", "100.65.1.1") {
		t.Fatal("account")
	}
	s.Self.UserID--
	s.CurrentTailnet.StableID = "other"
	if original == adbScope(s) {
		t.Fatal("tailnet")
	}
	for _, state := range []string{"NeedsLogin", "Stopped", "Starting"} {
		s.BackendState = state
		if adbScope(s) != "" {
			t.Fatal(state)
		}
	}
}
func TestADBGrantRecovery(t *testing.T) {
	path := filepath.Join(t.TempDir(), "grant")
	g := adbGrant{"account", "boot", strings.Repeat("0", 32)}
	if adbRead(path).allows("account", "boot") {
		t.Fatal("default")
	}
	if adbWrite(path, g) != nil || adbRead(path) != g || !g.allows("account", "boot") || g.allows("account", "other") {
		t.Fatal("session")
	}
	g.Boot = "persistent"
	if adbWrite(path, g) != nil || !adbRead(path).allows("account", "other") || g.allows("foreign", "other") || g.allows("account", "") {
		t.Fatal("boot")
	}
	if adbWrite(path, adbGrant{}) != nil || adbRead(path).Token != "" {
		t.Fatal("off")
	}
	os.WriteFile(path, []byte(`{"Token":`), 0600)
	if adbRead(path).allows("account", "boot") {
		t.Fatal("torn")
	}
}
func TestADBSocketOwnership(t *testing.T) {
	p := map[string]string{"ro.build.version.sdk": "35", "ro.debuggable": "0", "ro.adb.secure": "1", "sys.usb.ffs.ready": "1", "sys.usb.state": "mtp,adb", "init.svc.adbd": "running"}
	if !canPrepare(p) {
		t.Fatal("secure USB")
	}
	for key, val := range map[string]string{"ro.adb.secure": "0", "ro.debuggable": "1", "ro.build.version.sdk": "29", "sys.usb.ffs.ready": "0", "init.svc.adbd": "stopped", adbKey: "tcp:5555", "service.adb.tcp.port": "5555", "persist.adb.tcp.port": "5555", "service.adb.tls.port": "34231"} {
		prev := p[key]
		p[key] = val
		if canPrepare(p) {
			t.Fatal(key)
		}
		p[key] = prev
	}
	m := adbGrant{Token: strings.Repeat("b", 32)}
	p[adbKey] = ownedAddress(m)
	if !matchesLocal(p, m) {
		t.Fatal("owned")
	}
	p[adbKey] += "a"
	if matchesLocal(p, m) {
		t.Fatal("foreign")
	}
	for _, ip := range []string{"00000000", "00000000000000000000000000000000", "0100007F"} {
		table := "sl local_address\n 0: " + ip + ":15B3 - 0A - - - - - 123\n"
		if cleanSocketTable(table, map[string]bool{"123": true}) || !cleanSocketTable(table, map[string]bool{"456": true}) {
			t.Fatal(ip)
		}
	}
}
func TestADBRelayChallengeAndRevoke(t *testing.T) {
	for _, reply := range []string{"AUTH", "CNXN"} {
		r, pc := net.Pipe()
		l, android := net.Pipe()
		var revoked atomic.Bool
		done := make(chan struct{})
		go func() {
			relayADB(r, l, func() bool { return !revoked.Load() }, func() bool { return true })
			close(done)
		}()
		pc.SetDeadline(time.Now().Add(3 * time.Second))
		android.SetDeadline(time.Now().Add(3 * time.Second))
		var frame [24]byte
		copy(frame[:], "CNXN")
		if _, e := pc.Write(frame[:]); e != nil {
			t.Fatal(e)
		}
		if _, e := io.ReadFull(android, frame[:]); e != nil {
			t.Fatal(e)
		}
		copy(frame[:], reply)
		binary.LittleEndian.PutUint32(frame[20:], ^binary.LittleEndian.Uint32(frame[:]))
		binary.LittleEndian.PutUint32(frame[4:], 1)
		binary.LittleEndian.PutUint32(frame[12:], 20)
		if _, e := android.Write(frame[:]); e != nil {
			t.Fatal(e)
		}
		_, e := io.ReadFull(pc, frame[:])
		if reply == "AUTH" {
			if e != nil || string(frame[:4]) != "AUTH" {
				t.Fatal("lost challenge")
			}
			go pc.Write([]byte("signed"))
			if _, e := io.ReadFull(android, frame[:6]); e != nil || string(frame[:6]) != "signed" {
				t.Fatal("opaque relay")
			}
			revoked.Store(true)
		} else if e == nil {
			t.Fatal("unauthenticated connection")
		}
		select {
		case <-done:
		case <-time.After(time.Second):
			t.Fatal("failed close")
		}
		pc.Close()
		android.Close()
	}
}

func TestADBProbe(t *testing.T) {
	for _, n := range []int{19, 20} {
		a, b := net.Pipe()
		a.SetDeadline(time.Now().Add(time.Second))
		go func() {
			defer b.Close()
			var f [44]byte
			if _, e := io.ReadFull(b, f[:31]); e != nil || string(f[:4]) != "CNXN" {
				return
			}
			copy(f[:], "AUTH")
			binary.LittleEndian.PutUint32(f[4:], 1)
			binary.LittleEndian.PutUint32(f[12:], 20)
			binary.LittleEndian.PutUint32(f[20:], ^binary.LittleEndian.Uint32(f[:]))
			b.Write(f[:24+n])
		}()
		if probeChallenge(a) != (n == 20) {
			t.Fatal(n)
		}
		a.Close()
	}
}
