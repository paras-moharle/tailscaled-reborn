package bridge

import (
	"bytes"
	"context"
	"fmt"
	"io"
	"os"
	"os/exec"
	"strconv"
	"strings"
	"time"
)

const adbMarker = adbPolicy + ".local"
const adbAddress = "localabstract:reborn-adbd"
const adbKey = "service.adb.listen_addrs"

// Keep observations in memory and expose only eligibility and failure categories.
func adbProperties() map[string]string {
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	raw, e := exec.CommandContext(ctx, "/system/bin/getprop").Output()
	if e != nil {
		return nil
	}
	p := map[string]string{}
	for _, line := range strings.Split(string(raw), "\n") {
		k, v, ok := strings.Cut(line, "]: [")
		if ok {
			p[strings.TrimPrefix(k, "[")] = strings.TrimSuffix(v, "]")
		}
	}
	return p
}
func canPrepare(p map[string]string) bool {
	api, _ := strconv.Atoi(p["ro.build.version.sdk"])
	if api < 31 || p[adbKey] != "" || p["sys.usb.ffs.ready"] != "1" || !strings.Contains(","+p["sys.usb.state"]+",", ",adb,") {
		return false
	}
	copy := map[string]string{}
	for k, v := range p {
		copy[k] = v
	}
	copy[adbKey] = adbAddress
	return adbSecure(copy)
}
func supportsPrivateSocket() bool {
	f, e := os.Open("/apex/com.android.adbd/bin/adbd")
	if e != nil {
		return false
	}
	defer f.Close()
	// Bounded scan only at preparation, never in the packet path.
	b, e := io.ReadAll(io.LimitReader(f, 8<<20))
	return e == nil && bytes.Contains(b, []byte(adbKey)) && bytes.Contains(b, []byte("localabstract"))
}
func setADBProperty(key, value string) bool {
	ctx, cancel := context.WithTimeout(context.Background(), time.Second)
	defer cancel()
	return exec.CommandContext(ctx, "/system/bin/setprop", key, value).Run() == nil
}
func releaseLocal(boot string) bool {
	m := adbRead(adbMarker)
	if m.Token == "" {
		return true
	}
	if boot == "" {
		return false
	}
	if m.Boot == boot {
		p := adbProperties()
		if p == nil {
			return false
		}
		if p[adbKey] == ownedAddress(m) {
			if !setADBProperty(adbKey, "") {
				return false
			}
			after := adbProperties()
			if after == nil || after[adbKey] != "" {
				return false
			}
		}
	}
	return adbWrite(adbMarker, adbGrant{}) == nil
}
func prepareLocal(boot, scope string) bool {
	if boot == "" || !supportsPrivateSocket() || !canPrepare(adbProperties()) {
		return false
	}
	// Journal before changing only the previously empty, non-persistent property.
	m := adbGrant{scope, boot, fmt.Sprintf("%x", randomADBToken())}
	if adbWrite(adbMarker, m) != nil {
		return false
	}
	if !canPrepare(adbProperties()) || !setADBProperty(adbKey, ownedAddress(m)) || !matchesLocal(adbProperties(), m) || !setADBProperty("ctl.restart", "adbd") {
		releaseLocal(boot)
		return false
	}
	for i := 0; i < 12; i++ {
		time.Sleep(150 * time.Millisecond)
		if c, _ := adbEndpoint(); c != nil {
			c.Close()
			return true
		}
	}
	releaseLocal(boot)
	return false
}

// Verify that this specific daemon has no listening IP socket in either family.
func noADBListeners(pid int32) bool {
	root := fmt.Sprintf("/proc/%d/", pid)
	entries, e := os.ReadDir(root + "fd")
	if e != nil {
		return false
	}
	sockets := map[string]bool{}
	for _, ent := range entries {
		target, e := os.Readlink(root + "fd/" + ent.Name())
		if e != nil {
			return false
		}
		if strings.HasPrefix(target, "socket:[") {
			sockets[strings.TrimSuffix(target[8:], "]")] = true
		}
	}
	if len(sockets) == 0 {
		return false
	}
	for _, table := range []string{"tcp", "tcp6"} {
		data, e := os.ReadFile(root + "net/" + table)
		if e != nil || !cleanSocketTable(string(data), sockets) {
			return false
		}
	}
	return true
}
func cleanSocketTable(table string, sockets map[string]bool) bool {
	rows := strings.Split(strings.TrimSpace(table), "\n")
	if !strings.Contains(rows[0], "local_address") {
		return false
	}
	for _, row := range rows[1:] {
		fields := strings.Fields(row)
		if len(fields) < 10 || fields[3] == "0A" && sockets[fields[9]] {
			return false
		}
	}
	return true
}

func ownedAddress(m adbGrant) string { return adbAddress + "-" + m.Token }
func matchesLocal(p map[string]string, m adbGrant) bool {
	if len(m.Token) != 32 || p[adbKey] != ownedAddress(m) {
		return false
	}
	return adbSecure(p)
}
