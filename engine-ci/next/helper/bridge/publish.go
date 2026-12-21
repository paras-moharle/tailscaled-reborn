// Package bridge is built into the existing daemon executable. It has no listener.
package bridge

import (
	"crypto/rand"
	"crypto/sha256"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
	"unicode"

	"golang.org/x/sys/unix"
)

var errUnsafe = errors.New("invalid delivery")

func basenameOK(name string) bool {
	return name != "" && name != "." && name != ".." && !strings.ContainsAny(name, "/\\") && strings.IndexFunc(name, unicode.IsControl) < 0 && len(name) <= 255
}

// Walk components without following links. Android's /sdcard alias is
// normalized by the caller, never by resolving arbitrary paths as root.
func directory(path string) (int, error) {
	if !filepath.IsAbs(path) || filepath.Clean(path) != path || path == "/" {
		return -1, errUnsafe
	}
	fd, err := unix.Open("/", unix.O_DIRECTORY|unix.O_CLOEXEC, 0)
	if err != nil {
		return -1, err
	}
	for _, part := range strings.Split(path[1:], "/") {
		next, e := unix.Openat(fd, part, unix.O_DIRECTORY|unix.O_CLOEXEC|unix.O_NOFOLLOW, 0)
		unix.Close(fd)
		if e != nil {
			return -1, e
		}
		fd = next
	}
	return fd, nil
}

func same(dir int, name string, f *os.File) bool {
	var a, b unix.Stat_t
	return unix.Fstatat(dir, name, &a, unix.AT_SYMLINK_NOFOLLOW) == nil && unix.Fstat(int(f.Fd()), &b) == nil && a.Dev == b.Dev && a.Ino == b.Ino && a.Nlink == 1
}

func digest(file *os.File) (string, error) {
	if _, e := file.Seek(0, 0); e != nil {
		return "", e
	}
	h := sha256.New()
	_, e := io.Copy(h, file)
	return string(h.Sum(nil)), e
}

type copier func(io.Writer, io.Reader) (int64, error)

func publish(src, dst, name string, copyBytes copier) (string, error) {
	return publishFile(src, dst, name, copyBytes, nil)
}

func publishFile(src, dst, name string, copyBytes copier, guard *receiptGuard) (string, error) {
	if !basenameOK(name) || strings.HasSuffix(name, ".partial") || strings.HasSuffix(name, ".deleted") || src == dst {
		return "", errUnsafe
	}
	a, e := directory(src)
	if e != nil {
		return "", e
	}
	defer unix.Close(a)
	b, e := directory(dst)
	if e != nil {
		return "", e
	}
	defer unix.Close(b)
	var sa, sb unix.Stat_t
	if unix.Fstat(a, &sa) != nil || unix.Fstat(b, &sb) != nil || sa.Dev == sb.Dev && sa.Ino == sb.Ino {
		return "", errUnsafe
	}
	fd, e := unix.Openat(a, name, unix.O_RDONLY|unix.O_NOFOLLOW|unix.O_CLOEXEC|unix.O_NONBLOCK, 0)
	if e != nil {
		return "", e
	}
	in := os.NewFile(uintptr(fd), name)
	defer in.Close()
	st, e := in.Stat()
	if e != nil || !st.Mode().IsRegular() || !same(a, name, in) {
		return "", errUnsafe
	}
	return publishStream(b, name, in, st.Size(), copyBytes, func() bool {
		latest, e := in.Stat()
		return e == nil && latest.Size() == st.Size() && latest.ModTime().Equal(st.ModTime()) && same(a, name, in)
	}, func() error {
		if e := unix.Unlinkat(a, name, 0); e != nil {
			return e
		}
		return unix.Fsync(a)
	}, guard)
}

// Do not acknowledge the source until exclusive publication and directory sync.
func publishStream(b int, name string, in io.Reader, size int64, copyBytes copier, valid func() bool, ack func() error, guard *receiptGuard) (string, error) {
	if guard != nil {
		if _, err := os.Lstat(guard.path); !os.IsNotExist(err) {
			return "", errUnsafe
		}
	}
	var token [16]byte
	if _, e := rand.Read(token[:]); e != nil {
		return "", e
	}
	tmp := fmt.Sprintf(".tailbridge-%x.partial", token)
	fd, e := unix.Openat(b, tmp, unix.O_RDWR|unix.O_NOFOLLOW|unix.O_CLOEXEC|unix.O_CREAT|unix.O_EXCL, 0600)
	if e != nil {
		return "", e
	}
	out := os.NewFile(uintptr(fd), tmp)
	defer out.Close()
	defer func() {
		if same(b, tmp, out) {
			unix.Unlinkat(b, tmp, 0)
		}
	}()
	h := sha256.New()
	n, e := copyBytes(io.MultiWriter(out, h), in)
	if e != nil {
		return "", e
	}
	if n != size {
		return "", io.ErrUnexpectedEOF
	}
	if e = out.Sync(); e != nil {
		return "", e
	}
	got, e := digest(out)
	if e != nil || got != string(h.Sum(nil)) {
		return "", errors.New("destination verification failed")
	}
	ext := filepath.Ext(name)
	for _, compound := range []string{".tar.gz", ".tar.bz2", ".tar.xz", ".tar.zst"} {
		if strings.HasSuffix(name, compound) {
			ext = compound
		}
	}
	if ext == name {
		ext = ""
	}
	if guard != nil {
		if err := guard.arm(); err != nil {
			return "", err
		}
		defer guard.finish()
	}
	for i := 0; i < 10000; i++ {
		target := name
		if i > 0 {
			target = fmt.Sprintf("%s-%d%s", strings.TrimSuffix(name, ext), i, ext)
		}
		if !same(b, tmp, out) || !valid() {
			return "", errUnsafe
		}
		e = unix.Renameat2(b, tmp, b, target, unix.RENAME_NOREPLACE)
		if errors.Is(e, unix.EEXIST) {
			continue
		}
		if e != nil {
			return "", e
		}
		if guard != nil {
			guard.uncertain = true
		}
		if e = unix.Fsync(b); e != nil {
			return "", e
		}
		if !same(b, target, out) || !valid() {
			return "", errUnsafe
		}
		if e = ack(); e != nil {
			return "", e
		}
		if guard != nil {
			guard.uncertain = false
			// Publication and acknowledgement are final. A history write
			// failure must never trigger a second delivery.
			if err := guard.record(fmt.Sprintf("%x", token), name, target, got, n); err != nil {
				fmt.Fprintln(os.Stderr, "Taildrop history unavailable")
			}
		}
		return target, nil
	}
	return "", errors.New("too many collisions")
}
