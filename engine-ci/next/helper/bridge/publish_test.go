package bridge

import (
	"crypto/sha256"
	"errors"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"sync"
	"syscall"
	"testing"
)

func file(t *testing.T, dir, name, data string) {
	t.Helper()
	if err := os.WriteFile(filepath.Join(dir, name), []byte(data), 0600); err != nil {
		t.Fatal(err)
	}
}
func verify(t *testing.T, dir, name, data string) {
	t.Helper()
	b, err := os.ReadFile(filepath.Join(dir, name))
	if err != nil || sha256.Sum256(b) != sha256.Sum256([]byte(data)) {
		t.Fatal("digest mismatch", err)
	}
}
func TestCollisions(t *testing.T) {
	dst := t.TempDir()
	const name = "名字 $ file.tar.gz"
	file(t, dst, name, "prior")
	var wg sync.WaitGroup
	for _, data := range []string{"hello", "hello", "world", ""} {
		src := t.TempDir()
		file(t, src, name, data)
		wg.Add(1)
		go func() {
			defer wg.Done()
			got, e := publish(src, dst, name, io.Copy)
			if e != nil {
				t.Error(e)
				return
			}
			b, e := os.ReadFile(filepath.Join(dst, got))
			if e != nil || sha256.Sum256(b) != sha256.Sum256([]byte(data)) {
				t.Error("bad published bytes")
			}
			if _, e = os.Stat(filepath.Join(src, name)); !os.IsNotExist(e) {
				t.Error("source still present")
			}
		}()
	}
	wg.Wait()
	entries, _ := os.ReadDir(dst)
	if len(entries) != 5 {
		t.Fatalf("got %d", len(entries))
	}
	verify(t, dst, name, "prior")
}
func TestFailedCopy(t *testing.T) {
	for _, failure := range []error{syscall.ENOSPC, syscall.EACCES, io.ErrUnexpectedEOF, nil} {
		src, dst := t.TempDir(), t.TempDir()
		file(t, src, "x", "original")
		_, err := publish(src, dst, "x", func(w io.Writer, r io.Reader) (int64, error) {
			n, _ := io.CopyN(w, r, 1)
			return n, failure
		})
		if err == nil {
			t.Fatal("truncated transfer accepted")
		}
		verify(t, src, "x", "original")
		if entries, _ := os.ReadDir(dst); len(entries) != 0 {
			t.Fatal("temporary leak")
		}
	}
}
func TestRejectUnsafe(t *testing.T) {
	src, dst := t.TempDir(), t.TempDir()
	file(t, src, "original", "keep")
	file(t, src, "x.partial", "working")
	file(t, src, "x.deleted", "marker")
	if err := os.Symlink("original", filepath.Join(src, "link")); err != nil {
		t.Fatal(err)
	}
	for _, name := range []string{"link", "../original", "a/b", "a\nb", "..", "x.partial", "x.deleted", "."} {
		if _, e := publish(src, dst, name, io.Copy); e == nil {
			t.Fatal("unsafe input")
		}
	}
	if err := os.Symlink(dst, filepath.Join(src, "dest")); err != nil {
		t.Fatal(err)
	}
	if _, e := publish(src, filepath.Join(src, "dest"), "original", io.Copy); e == nil {
		t.Fatal("link followed")
	}
	verify(t, src, "original", "keep")
}
func TestCrossVolume(t *testing.T) {
	dir, e := os.MkdirTemp("/dev/shm", "reborn-")
	if e != nil {
		t.Skip("shared memory filesystem unavailable")
	}
	defer os.RemoveAll(dir)
	src := t.TempDir()
	var a, b syscall.Stat_t
	if syscall.Stat(src, &a) != nil || syscall.Stat(dir, &b) != nil || a.Dev == b.Dev {
		t.Skip("need separate filesystems")
	}
	file(t, src, "x", "distinct")
	if _, e = publish(src, dir, "x", io.Copy); e != nil {
		t.Fatal(e)
	}
	verify(t, dir, "x", "distinct")
}
func TestInterruptedSourceReplacement(t *testing.T) {
	src, dst := t.TempDir(), t.TempDir()
	file(t, src, "x", "original")
	_, e := publish(src, dst, "x", func(w io.Writer, r io.Reader) (int64, error) {
		n, e := io.Copy(w, r)
		if err := os.Rename(filepath.Join(src, "x"), filepath.Join(src, "saved")); err != nil {
			t.Fatal(err)
		}
		file(t, src, "x", "new")
		return n, e
	})
	if !errors.Is(e, errUnsafe) {
		t.Fatal(e)
	}
	verify(t, src, "x", "new")
	verify(t, src, "saved", "original")
}

func TestProcessDeath(t *testing.T) {
	if root := os.Getenv("REBORN_CRASH_FIXTURE"); root != "" {
		publish(root+"/src", root+"/dst", "test", func(w io.Writer, r io.Reader) (int64, error) {
			if _, err := io.CopyN(w, r, 2); err != nil {
				return 0, err
			}
			os.Exit(71)
			return 0, nil
		})
		t.Fatal("did not interrupt copy")
	}
	root := t.TempDir()
	src, dst := root+"/src", root+"/dst"
	for _, path := range []string{src, dst} {
		if e := os.Mkdir(path, 0700); e != nil {
			t.Fatal(e)
		}
	}
	file(t, src, "test", "kept")
	child := exec.Command(os.Args[0], "-test.run=^TestProcessDeath$")
	child.Env = append(os.Environ(), "REBORN_CRASH_FIXTURE="+root)
	var exit *exec.ExitError
	if !errors.As(child.Run(), &exit) || exit.ExitCode() != 71 {
		t.Fatal("fault not reached")
	}
	verify(t, src, "test", "kept")
	if _, e := os.Stat(dst + "/test"); !os.IsNotExist(e) {
		t.Fatal("partial visible")
	}
	if _, e := publish(src, dst, "test", io.Copy); e != nil {
		t.Fatal(e)
	}
	verify(t, dst, "test", "kept")
}

func TestUnknownCommand(t *testing.T) {
	if handled, _ := Dispatch([]string{"status"}); handled {
		t.Fatal("intercepted upstream")
	}
	if handled, code := Dispatch([]string{"--reborn-publish", "/private", "/tmp", "x"}); !handled || code == 0 {
		t.Fatal("unknown paths permitted")
	}
}
