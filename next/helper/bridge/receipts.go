package bridge

import (
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"golang.org/x/sys/unix"
	"io"
	"os"
	"path/filepath"
	"time"
)

const receiptLimit = 30
const receiptBytes = 512 << 10

type arrival struct {
	ID, Original, Published, Folder, Hash, Account, Outcome string
	Bytes, At                                               int64
}

// The directory is private to the module. A reader sees the old or new set.
// Writers already hold receive-sweep.lock, including a history-only removal.
func readArrivals(root string) ([]arrival, error) {
	// A synced snapshot awaiting promotion is newer than the main file.
	rows, e := readSnapshot(filepath.Join(root, ".receipts-v1.ready"))
	if !os.IsNotExist(e) {
		return rows, e
	}
	rows, e = readSnapshot(filepath.Join(root, "receipts-v1.json"))
	if os.IsNotExist(e) {
		return []arrival{}, nil
	}
	return rows, e
}
func readSnapshot(path string) ([]arrival, error) {
	fd, e := unix.Open(path, unix.O_RDONLY|unix.O_CLOEXEC|unix.O_NOFOLLOW|unix.O_NONBLOCK, 0)
	if e != nil {
		return nil, e
	}
	f := os.NewFile(uintptr(fd), "receipts")
	defer f.Close()
	st, e := f.Stat()
	if e != nil || !st.Mode().IsRegular() || st.Size() > receiptBytes {
		return nil, errUnsafe
	}
	data, e := io.ReadAll(io.LimitReader(f, receiptBytes+1))
	var rows []arrival
	if e != nil || len(data) > receiptBytes || json.Unmarshal(data, &rows) != nil || rows == nil || len(rows) > receiptLimit {
		return nil, errUnsafe
	}
	return rows, nil
}

func writeArrivals(root string, rows []arrival) error {
	data, e := json.Marshal(rows)
	if e != nil || len(data) > receiptBytes {
		return errUnsafe
	}
	f, e := os.CreateTemp(root, ".receipt-history-")
	if e != nil {
		return e
	}
	defer os.Remove(f.Name())
	if _, e = f.Write(data); e == nil {
		e = f.Sync()
	}
	if ce := f.Close(); e != nil || ce != nil {
		return errUnsafe
	}
	d, e := os.Open(root)
	if e != nil {
		return e
	}
	defer d.Close()
	ready := filepath.Join(root, ".receipts-v1.ready")
	if e = os.Rename(f.Name(), ready); e != nil {
		return e
	}
	if e = d.Sync(); e != nil {
		return e
	}
	if e = os.Rename(ready, filepath.Join(root, "receipts-v1.json")); e != nil {
		return e
	}
	return d.Sync()
}

func addArrival(root string, row arrival) error {
	rows, e := readArrivals(root)
	if e != nil {
		return e
	}
	for _, old := range rows {
		if old.ID == row.ID {
			return nil
		}
	}
	rows = append([]arrival{row}, rows...)
	return writeArrivals(root, rows[:min(len(rows), receiptLimit)])
}

func (g *receiptGuard) record(id, original, published, hash string, size int64) error {
	account := ""
	if g.scope != "direct" {
		account = fmt.Sprintf("%x", sha256.Sum256([]byte(g.scope)))
	}
	row := arrival{id, original, published, g.folder, base64.RawURLEncoding.EncodeToString([]byte(hash)), account, "published", size, time.Now().UnixMilli()}
	return addArrival(filepath.Dir(g.path), row)
}

func receiptHistory(path string, remove bool, in io.Reader, out io.Writer) error {
	root := filepath.Dir(path)
	if remove {
		release, e := acquire(path, "receive-sweep", false)
		if e != nil {
			return e
		}
		defer release()
		data, e := io.ReadAll(io.LimitReader(in, 4097))
		var ids []string
		if e != nil || len(data) > 4096 || json.Unmarshal(data, &ids) != nil || len(ids) == 0 || len(ids) > receiptLimit {
			return errUnsafe
		}
		rows, e := readArrivals(root)
		if e != nil {
			return e
		}
		drop := make(map[string]bool)
		for _, id := range ids {
			if len(id) != 32 {
				return errUnsafe
			}
			drop[id] = true
		}
		keep := rows[:0]
		for _, row := range rows {
			if !drop[row.ID] {
				keep = append(keep, row)
			}
		}
		if e = writeArrivals(root, keep); e != nil {
			return e
		}
	}
	rows, e := readArrivals(root)
	if e != nil {
		return e
	}
	return json.NewEncoder(out).Encode(map[string]any{"Contract": 1, "Files": rows})
}
