package bridge

import (
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"

	"golang.org/x/sys/unix"
)

var errBusy = errors.New("Reborn operation busy or lock unavailable")

// Same kernel locks as the updater. No waiting or upgrades. The shell already
// owns lifecycle.lock for structured session/admin writes. Direct native CLI
// account changes must acquire lifecycle first. Sends never request lifecycle.
func acquire(path, name string, shared bool) (func(), error) {
	fd, err := unix.Open(filepath.Join(filepath.Dir(path), name+".lock"), unix.O_CREAT|unix.O_RDWR|unix.O_NOFOLLOW|unix.O_CLOEXEC, 0600)
	if err != nil {
		return nil, errBusy
	}
	mode := unix.LOCK_EX
	if shared {
		mode = unix.LOCK_SH
	}
	if unix.Flock(fd, mode|unix.LOCK_NB) != nil {
		unix.Close(fd)
		return nil, errBusy
	}
	return func() { unix.Close(fd) }, nil
}

// Only inspect the native command, never a filename or command argument.
func nativeGuard(path string, args []string) (func(), error) {
	for len(args) > 0 {
		arg := args[0]
		args = args[1:]
		switch arg {
		case "-socket", "--socket":
			if len(args) > 0 {
				args = args[1:]
			}
			continue
		case "--":
			continue
		case "file":
			release, err := acquire(path, "transfer", true)
			if err != nil {
				return nil, err
			}
			if len(args) == 0 || args[0] != "get" {
				return release, nil
			}
			sweep, err := acquire(path, "receive-sweep", false)
			if err != nil {
				release()
				return nil, err
			}
			return func() { sweep(); release() }, nil
		case "switch", "login", "logout", "up", "down":
			lifecycle, err := acquire(path, "lifecycle", false)
			if err != nil {
				return nil, err
			}
			transfer, err := acquire(path, "transfer", false)
			if err != nil {
				lifecycle()
				return nil, err
			}
			return func() { transfer(); lifecycle() }, nil
		}
		if !strings.HasPrefix(arg, "-") {
			break
		}
	}
	return func() {}, nil
}

// The CLI can call os.Exit. The kernel also releases locks on exit or kill.
func RunCLI(run func()) {
	release, err := nativeGuard(socket, os.Args[1:])
	if err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
	defer release()
	run()
}

// The shell retains both open file descriptions throughout the sweep.
// Reasserting the same flock on an inherited descriptor does not nest it.
func sweepLocks(path string) bool {
	for _, l := range []struct {
		fd, mode int
		name     string
	}{{5, unix.LOCK_SH, "transfer"}, {6, unix.LOCK_EX, "receive-sweep"}} {
		var fd, expected unix.Stat_t
		if unix.Fstat(l.fd, &fd) != nil || unix.Lstat(filepath.Join(filepath.Dir(path), l.name+".lock"), &expected) != nil ||
			fd.Mode&unix.S_IFMT != unix.S_IFREG || fd.Ino != expected.Ino || fd.Dev != expected.Dev ||
			unix.Flock(l.fd, l.mode|unix.LOCK_NB) != nil {
			return false
		}
	}
	return true
}
