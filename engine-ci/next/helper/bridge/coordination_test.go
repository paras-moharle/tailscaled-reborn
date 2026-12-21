package bridge

import (
	"bytes"
	"context"
	"errors"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"testing"
)

func TestCoordination(t *testing.T) {
	path := filepath.Join(t.TempDir(), "tailscaled.sock")
	release, err := nativeGuard(path, []string{"--socket", path, "file", "cp"})
	if err != nil {
		t.Fatal(err)
	}
	second, err := acquire(path, "transfer", true)
	if err != nil {
		t.Fatal(err)
	}
	release()
	for _, action := range []string{"switch", "remove", "add", "connection", "dns-policy", "accept", "snat", "offer", "exit", "lan", "routes"} {
		if got := adminApply(path, administration{}, adminEdit{Action: action}); got != "busy" {
			t.Fatal(action, got)
		}
	}
	for _, action := range []string{"login", "logout", "begin", "resume"} {
		if !errors.Is(session(path, action, bytes.NewReader(nil), io.Discard), errBusy) {
			t.Fatal(action)
		}
	}
	for _, action := range []string{"switch", "login", "logout", "up", "down"} {
		if _, err := nativeGuard(path, []string{"--socket=" + path, action}); !errors.Is(err, errBusy) {
			t.Fatal(action, err)
		}
	}
	free, err := nativeGuard(path, []string{"status", "login"})
	if err != nil {
		t.Fatal(err)
	}
	free()
	second()
	done, err := nativeGuard(path, []string{"logout"})
	if err != nil {
		t.Fatal("leaked lifecycle lock", err)
	}
	if !errors.Is(send(context.Background(), path, bytes.NewReader(nil)), errBusy) {
		t.Fatal("send admitted during logout")
	}
	if _, err := nativeGuard(path, []string{"file", "get"}); !errors.Is(err, errBusy) {
		t.Fatal(err)
	}
	done()
	again, err := nativeGuard(path, []string{"file", "cp"})
	if err != nil {
		t.Fatal(err)
	}
	again()
}

func TestReleaseOnKill(t *testing.T) {
	if path := os.Getenv("REBORN_TEST_CHILD_SOCKET"); path != "" {
		release, err := nativeGuard(path, []string{"login"})
		if err != nil {
			t.Fatal(err)
		}
		defer release()
		os.Stdout.Write([]byte{'L'})
		io.Copy(io.Discard, os.Stdin)
		return
	}
	path := filepath.Join(t.TempDir(), "test.sock")
	cmd := exec.Command(os.Args[0], "-test.run=^TestReleaseOnKill$")
	cmd.Env = append(os.Environ(), "REBORN_TEST_CHILD_SOCKET="+path)
	in, err := cmd.StdinPipe()
	if err != nil {
		t.Fatal(err)
	}
	defer in.Close()
	out, err := cmd.StdoutPipe()
	if err != nil {
		t.Fatal(err)
	}
	if err = cmd.Start(); err != nil {
		t.Fatal(err)
	}
	defer cmd.Process.Kill()
	var ready [1]byte
	if _, err = io.ReadFull(out, ready[:]); err != nil || ready[0] != 'L' {
		t.Fatal("child did not lock")
	}
	if _, err := acquire(path, "transfer", true); !errors.Is(err, errBusy) {
		t.Fatal(err)
	}
	if err = cmd.Process.Kill(); err != nil {
		t.Fatal(err)
	}
	cmd.Wait()
	done, err := nativeGuard(path, []string{"switch"})
	if err != nil {
		t.Fatal(err)
	}
	done()
}
