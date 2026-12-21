package bridge

import (
	"encoding/json"
	"io"
	"os"
	"path/filepath"
	"regexp"
	"strings"

	"golang.org/x/sys/unix"
)

const defaultFolder = "/storage/emulated/0/Download/Tailscale"

var externalVolume = regexp.MustCompile("^/storage/([0-9a-fA-F]{4}-[0-9a-fA-F]{4}|emulated/0)/(.+)$")

func folderOK(path string) bool {
	m := externalVolume.FindStringSubmatch(path)
	if m == nil || len(path) > 2048 || filepath.Clean(path) != path || path == downloads || strings.HasPrefix(path, downloads+"/") {
		return false
	}
	for _, part := range strings.Split(m[2], "/") {
		if !basenameOK(part) {
			return false
		}
	}
	return !strings.EqualFold(strings.Split(m[2], "/")[0], "Android")
}

func folder(root, op string, input io.Reader, out io.Writer) error {
	file := filepath.Join(root, "taildrop.dir")
	if st, e := os.Lstat(file); e == nil && (!st.Mode().IsRegular() || st.Size() > 2049) || e != nil && !os.IsNotExist(e) {
		return errUnsafe
	}
	// Both set operations enter through the CLI lifecycle lock. Re-read
	// after locking, before creating any destination or temporary file.
	if op == "compare" {
		var request struct{ Expected, Folder string }
		raw, err := io.ReadAll(io.LimitReader(input, 16385))
		if err != nil || len(raw) > 16384 || json.Unmarshal(raw, &request) != nil || !folderOK(request.Folder) {
			return errUnsafe
		}
		prior, err := os.ReadFile(file)
		actual := storage(strings.TrimSuffix(string(prior), "\n"))
		if os.IsNotExist(err) {
			actual = defaultFolder
		} else if err != nil {
			return errUnsafe
		}
		if actual != request.Expected {
			return errUnsafe
		}
		op = "set"
		input = strings.NewReader(request.Folder)
	}
	if op == "set" {
		raw, e := io.ReadAll(io.LimitReader(input, 2050))
		if e != nil || len(raw) > 2049 {
			return errUnsafe
		}
		path := storage(strings.TrimSuffix(string(raw), "\n"))
		if !folderOK(path) {
			return errUnsafe
		}
		if path != defaultFolder {
			fd, e := directory(path)
			if e != nil {
				return e
			}
			unix.Close(fd)
		}
		f, e := os.CreateTemp(root, ".receive-")
		if e != nil {
			return e
		}
		defer os.Remove(f.Name())
		_, e = f.WriteString(path + "\n")
		if e == nil {
			e = f.Sync()
		}
		if closeErr := f.Close(); e != nil || closeErr != nil {
			return errUnsafe
		}
		if os.Rename(f.Name(), file) != nil {
			return errUnsafe
		}
	} else if op != "show" {
		return errUnsafe
	}
	raw, e := os.ReadFile(file)
	path := storage(strings.TrimSuffix(string(raw), "\n"))
	if os.IsNotExist(e) {
		path = defaultFolder
	} else if e != nil || !folderOK(path) {
		return errUnsafe
	}
	return json.NewEncoder(out).Encode(map[string]any{"Contract": 1, "Folder": path})
}
