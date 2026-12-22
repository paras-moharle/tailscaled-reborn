package bridge

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"os"
	"strings"
	"time"
)

const downloads = "/storage/emulated/0/Download/Taildrop"

func storage(s string) string {
	if strings.HasPrefix(s, "/sdcard/") {
		return "/storage/emulated/0/" + s[len("/sdcard/"):]
	}
	return s
}

// Invoked only by explicit daemon subcommands. Ordinary Tailscale invocations
// continue through the upstream main function unchanged.
const bridgeFeatures = "publish-v1 collect-v1 receipts-v1 send-v1 snapshot-v1 session-v1 generations-v1 routing-v1 dns-health-v1 admin-v1 resolvers-v1 nextdns-v1 incoming-v1 folder-v1 drive-read-v1 drive-read-v2 drive-create-v1 session-v2 connection-v1 peer-check-v1 network-inspect-v1 dns-policy-v1 service-v1 adb-tailnet-v1"

func Dispatch(args []string) (handled bool, code int) {
	if len(args) == 0 {
		return false, 0
	}
	switch args[0] {
	case "--reborn-health":
		if len(args) != 1 || os.Geteuid() != 0 || !serviceHealth(socket) {
			return true, 1
		}
		return true, 0
	case "--reborn-adb":
		if len(args) != 3 || adbControl(args[1], args[2], os.Stdout) != nil {
			return true, 1
		}
		return true, 0
	case "--reborn-peer-check":
		if len(args) != 1 || os.Geteuid() != 0 || checkPeer(socket, os.Stdin, os.Stdout) != nil {
			return true, 1
		}
		return true, 0
	case "--reborn-drive-create":
		if len(args) != 1 || os.Geteuid() != 0 || driveCreate(socket, os.Stdin, os.Stdout) != nil {
			return true, 1
		}
		return true, 0
	case "--reborn-drive":
		if len(args) != 1 || os.Geteuid() != 0 || drive(socket, os.Stdin, os.Stdout) != nil {
			return true, 1
		}
		return true, 0
	case "--reborn-folder":
		if len(args) != 2 || os.Geteuid() != 0 {
			return true, 2
		}
		if folder("/data/adb/tailscale", args[1], os.Stdin, os.Stdout) != nil {
			return true, 1
		}
		return true, 0
	case "--reborn-incoming":
		if len(args) != 1 || os.Geteuid() != 0 {
			return true, 2
		}
		if receiveEvents(socket, os.Stdout) != nil {
			return true, 1
		}
		return true, 0
	case "--reborn-resolvers", "--reborn-nextdns":
		if len(args) != 1 || os.Geteuid() != 0 {
			return true, 2
		}
		var expected string
		if args[0] == "--reborn-nextdns" {
			data, e := io.ReadAll(io.LimitReader(os.Stdin, 129))
			if e != nil || len(data) > 128 || nextProfile(string(data)) == "" {
				return true, 2
			}
			expected = string(data)
		}
		report, err := resolvers(socket, expected)
		if err != nil || json.NewEncoder(os.Stdout).Encode(report) != nil {
			return true, 1
		}
		return true, 0
	case "--reborn-admin":
		if len(args) != 2 || os.Geteuid() != 0 {
			return true, 2
		}
		return true, admin(socket, args[1], os.Stdin, os.Stdout)
	case "--reborn-session":
		if len(args) != 2 || os.Geteuid() != 0 {
			return true, 2
		}
		if session(socket, args[1], os.Stdin, os.Stdout) != nil {
			return true, 1
		}
		return true, 0
	case "--reborn-dns-health":
		if len(args) != 1 || os.Geteuid() != 0 {
			return true, 2
		}
		health, err := dnsHealth(socket)
		if err != nil || json.NewEncoder(os.Stdout).Encode(health) != nil {
			return true, 1
		}
		return true, 0
	case "--reborn-network":
		if len(args) != 1 || os.Geteuid() != 0 {
			return true, 2
		}
		flags, e := preferences(socket)
		if e != nil || json.NewEncoder(os.Stdout).Encode(flags) != nil {
			return true, 1
		}
		return true, 0
	case "--reborn-snapshot":
		if len(args) != 1 || os.Geteuid() != 0 {
			return true, 2
		}
		s, e := readModuleSnapshot(socket)
		if e != nil || json.NewEncoder(os.Stdout).Encode(s) != nil {
			return true, 1
		}
		return true, 0
	case "--reborn-capabilities":
		fmt.Println(bridgeFeatures)
		return true, 0
	case "--reborn-send":
		if len(args) != 1 || os.Geteuid() != 0 {
			return true, 2
		}
		ctx, cancel := context.WithTimeout(context.Background(), 24*time.Hour)
		defer cancel()
		if send(ctx, socket, os.Stdin) != nil {
			return true, 1
		}
		fmt.Println("accepted")
		return true, 0
	case "--reborn-receipts":
		if len(args) != 2 || os.Geteuid() != 0 || (args[1] != "list" && args[1] != "remove") {
			return true, 2
		}
		if receiptHistory(socket, args[1] == "remove", os.Stdin, os.Stdout) != nil {
			return true, 1
		}
		return true, 0
	case "--reborn-collect":
		if !sweepLocks(socket) {
			return true, 1
		}
		if len(args) != 3 || os.Geteuid() != 0 || !folderOK(storage(args[1])) {
			return true, 2
		}
		if collectWaiting(socket, storage(args[1]), args[2], os.Stdout) != nil {
			return true, 1
		}
		return true, 0
	case "--reborn-publish":
		if !sweepLocks(socket) {
			return true, 1
		}
		if len(args) != 4 || os.Geteuid() != 0 {
			return true, 2
		}
		src, dst := storage(args[1]), storage(args[2])
		if src != downloads || !folderOK(dst) {
			return true, 2
		}
		guard := receipt(socket, "direct", args[3])
		guard.folder = dst
		name, err := publishFile(src, dst, args[3], io.Copy, guard)
		if err != nil {
			return true, 1
		}
		fmt.Println(name)
		return true, 0
	}
	return false, 0
}
