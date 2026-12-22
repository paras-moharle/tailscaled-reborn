package update

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"os"
	"path/filepath"
	"reflect"
	"slices"
	"strings"

	"golang.org/x/sys/unix"
)

// State and inboxes are never beneath this store. Active is always the last
// committed generation, including while Pending is being probed.
type journal struct {
	Phase                                 string `json:",omitempty"`
	Current, Fallback                     identity
	PendingState, RollbackState           string
	Retired                               []string `json:",omitempty"`
	ObservedDigest                        string
	ObservedAt                            int64
	Active, Previous, Pending, Quarantine string
	Trust                                 Floor
}
type store struct {
	dir           string
	beforeSwitch  func(journal) error
	beforeRestore func(journal) error
	// Tests can model power loss immediately after a durable boundary.
	boundary func(string) error
}

func syncDir(dir string) error {
	f, e := os.Open(dir)
	if e != nil {
		return e
	}
	defer f.Close()
	return f.Sync()
}
func atomic(path string, data []byte, mode os.FileMode) error {
	return writeAtomic(path, data, mode, nil)
}
func writeAtomic(path string, data []byte, mode os.FileMode, track func(*os.File) error) error {
	dir := filepath.Dir(path)
	f, e := os.CreateTemp(dir, ".reborn-")
	if e != nil {
		return e
	}
	defer os.Remove(f.Name())
	defer f.Close()
	if track != nil {
		if e = track(f); e != nil {
			return e
		}
	}
	if _, e = f.Write(data); e != nil {
		return e
	}
	if e = f.Chmod(mode); e != nil {
		return e
	}
	if e = f.Sync(); e != nil {
		return e
	}
	if e = f.Close(); e != nil {
		return e
	}
	if e = os.Rename(f.Name(), path); e != nil {
		return e
	}
	return syncDir(dir)
}

var busy = errors.New("operation busy")

func lock(path string) (*os.File, error) {
	f, e := os.OpenFile(path, os.O_CREATE|os.O_RDWR|unix.O_NOFOLLOW|unix.O_NONBLOCK, 0600)
	if e != nil {
		return nil, e
	}
	st, e := f.Stat()
	if e != nil || !st.Mode().IsRegular() || unix.Flock(int(f.Fd()), unix.LOCK_EX|unix.LOCK_NB) != nil {
		f.Close()
		return nil, busy
	}
	return f, nil
}
func regular(path string) (*os.File, error) {
	f, e := os.OpenFile(path, os.O_RDONLY|unix.O_NOFOLLOW|unix.O_NONBLOCK, 0)
	if e != nil {
		return nil, e
	}
	st, e := f.Stat()
	if e != nil || !st.Mode().IsRegular() {
		f.Close()
		return nil, rejected
	}
	return f, nil
}
func valid(s string) bool {
	b, e := hex.DecodeString(s)
	return e == nil && len(b) == 32 && hex.EncodeToString(b) == s
}
func verify(path, id string) error {
	if !valid(id) {
		return rejected
	}
	f, e := regular(path)
	if e != nil {
		return e
	}
	defer f.Close()
	h := sha256.New()
	n, e := io.Copy(h, io.LimitReader(f, maxBinary+1))
	if e != nil || n > maxBinary || hex.EncodeToString(h.Sum(nil)) != id {
		return rejected
	}
	return nil
}
func (s store) path(id string) string { return filepath.Join(s.dir, "generations", id) }
func (s store) live() string          { return filepath.Join(s.dir, "bin", "tailscaled") }
func (s store) checkpoint(label string) error {
	if s.boundary != nil {
		return s.boundary(label)
	}
	return nil
}
func (s store) save(j journal) error {
	b, e := json.Marshal(j)
	if e != nil {
		return e
	}
	return atomic(s.path("state.json"), b, 0600)
}
func (s store) load() (journal, error) {
	var j journal
	f, e := regular(s.path("state.json"))
	if e != nil {
		return j, e
	}
	defer f.Close()
	b, e := bounded(f, 2*maxMeta)
	if e != nil || !unique(b) || json.Unmarshal(b, &j) != nil || !valid(j.Active) {
		return journal{}, rejected
	}
	for _, id := range j.Retired {
		if !valid(id) {
			return journal{}, rejected
		}
	}
	for _, id := range []string{j.Previous, j.Pending, j.Quarantine, j.Trust.Digest} {
		if id != "" && !valid(id) {
			return journal{}, rejected
		}
	}
	return j, nil
}
func (s store) prepare() error {
	for _, dir := range []string{s.dir, filepath.Join(s.dir, "bin"), s.path("")} {
		if dir == s.path("") {
			if e := os.Mkdir(dir, 0700); e != nil && !errors.Is(e, os.ErrExist) {
				return e
			}
		}
		info, e := os.Lstat(dir)
		if e != nil || !info.IsDir() || info.Mode().Perm()&0022 != 0 {
			return rejected
		}
	}
	return nil
}
func (s store) stage(id string, b []byte) error {
	if !valid(id) || digest(b) != id {
		return rejected
	}
	if _, e := os.Lstat(s.path(id)); e == nil {
		return verify(s.path(id), id)
	} else if !errors.Is(e, os.ErrNotExist) {
		return e
	}
	if e := writeAtomic(s.path(id), b, 0755, s.trackPartial); e != nil {
		return e
	}
	return verify(s.path(id), id)
}
func (s store) selectGeneration(id string) error {
	if e := verify(s.path(id), id); e != nil {
		return e
	}
	// Use a new name and a same-volume hard link. Never write the live inode.
	dir := filepath.Dir(s.live())
	tmp, e := os.MkdirTemp(dir, ".select-")
	if e != nil {
		return e
	}
	defer os.Remove(tmp)
	next := filepath.Join(tmp, "tailscaled")
	if e = os.Link(s.path(id), next); e != nil {
		return e
	}
	defer os.Remove(next)
	if e = os.Rename(next, s.live()); e != nil {
		return e
	}
	if e = syncDir(dir); e != nil {
		return e
	}
	return verify(s.live(), id)
}

// The probe must check process ownership, LocalAPI health and identity. A nil
// probe is permitted only for pre-start recovery, never commitment.
type probe func(string) error

func (s store) recover(j journal, check probe) error {
	if j.Pending == "" {
		return verify(s.live(), j.Active)
	}
	// An empty phase belongs to an older controller. It is ambiguous.
	if j.Phase == "prepared" || j.Phase == "quiescing" {
		return s.abortUnselected(j)
	}
	if s.beforeRestore != nil {
		if e := s.beforeRestore(j); e != nil {
			return e
		}
	}
	if e := s.selectGeneration(j.Active); e != nil {
		return e
	}
	if check != nil {
		if e := check(j.Active); e != nil {
			return e
		}
	}
	if j.Pending != j.Previous {
		j.retire(j.Quarantine)
		j.Quarantine = j.Pending
	}
	j.Phase = ""
	j.PendingState = ""
	j.Pending = ""
	return s.save(j)
}

// Under controller and lifecycle locks. A durable switching barrier is
// mandatory before the link can change. Never infer history from a link alone.
func (s store) abortUnselected(j journal) error {
	current, e := s.load()
	if e != nil || !reflect.DeepEqual(current, j) || j.Pending == "" || j.Pending == j.Active ||
		(j.Phase != "prepared" && j.Phase != "quiescing") ||
		verify(s.live(), j.Active) != nil || verify(s.path(j.Active), j.Active) != nil {
		return rejected
	}
	j.Phase, j.Pending, j.PendingState = "", "", ""
	return s.save(j)
}
func (s store) activate(j journal, next string, check probe) error {
	if check == nil || j.Pending != "" || next == j.Active || next == j.Quarantine ||
		verify(s.live(), j.Active) != nil || verify(s.path(j.Active), j.Active) != nil || verify(s.path(next), next) != nil {
		return rejected
	}
	j.Phase = "prepared"
	j.Pending = next
	if e := s.save(j); e != nil {
		return e
	}
	if e := s.checkpoint("prepared"); e != nil {
		return e
	}
	j.Phase = "quiescing"
	if e := s.save(j); e != nil {
		return e
	}
	if e := s.checkpoint("quiescing"); e != nil {
		return e
	}
	if s.beforeSwitch != nil {
		if e := s.beforeSwitch(j); e != nil {
			return errors.Join(e, s.abortUnselected(j))
		}
	}
	j.Phase = "switching"
	if e := s.save(j); e != nil {
		return e
	}
	if e := s.selectGeneration(next); e != nil {
		return errors.Join(e, s.recover(j, check))
	}
	j.Phase = "switched"
	if e := s.save(j); e != nil {
		return e
	}
	if e := s.checkpoint("switched"); e != nil {
		return e
	}
	if e := check(next); e != nil {
		return errors.Join(e, s.recover(j, check))
	}
	if e := s.checkpoint("probed"); e != nil {
		return e
	}
	// An explicit rollback cannot cause the rejected build to auto-install again.
	if next == j.Previous {
		j.retire(j.Quarantine)
		j.Quarantine = j.Active
	}
	j.retire(j.Previous)
	candidate := j.Trust.identity()
	if next == j.Previous {
		candidate = j.Fallback
	}
	j.Current, j.Fallback = candidate, j.Current
	j.Phase = ""
	j.RollbackState, j.PendingState = j.PendingState, ""
	j.Active, j.Previous, j.Pending = next, j.Active, ""
	if e := s.save(j); e != nil {
		return e
	}
	if e := s.checkpoint("committed"); e != nil {
		return e
	}
	s.collect(j)
	return nil
}

// Retirement is recorded atomically with the generation switch. Never sweep
// the directory by filename. Unknown files are outside updater ownership.
func (j *journal) retire(id string) {
	if valid(id) && !slices.Contains(j.Retired, id) {
		j.Retired = append(j.Retired, id)
	}
}

// Caller owns update.lock. Interrupted cleanup is replayable. A cleanup error
// cannot undo a verified activation or make a healthy daemon fail to boot.
func (s store) collect(j journal) {
	if len(j.Retired) == 0 || j.Pending != "" || verify(s.live(), j.Active) != nil ||
		verify(s.path(j.Active), j.Active) != nil || (j.Previous != "" && verify(s.path(j.Previous), j.Previous) != nil) {
		return
	}
	var keep []string
	for _, id := range j.Retired {
		if !valid(id) || id == j.Active || id == j.Previous || id == j.Quarantine {
			continue
		}
		path := s.path(id)
		if _, err := os.Lstat(path); errors.Is(err, os.ErrNotExist) {
			continue
		}
		if verify(path, id) != nil || os.Remove(path) != nil {
			keep = append(keep, id)
		}
	}
	if len(keep) != len(j.Retired) && syncDir(s.path("")) == nil {
		j.Retired = keep
		_ = s.save(j)
	}
}

// Only remove the exact temporary inode recorded before writing engine data.
// A committed digest, controller hardlink or unrelated lookalike is never swept.
type partial struct {
	Name          string
	Device, Inode uint64
}

func (s store) partialPath() string { return filepath.Join(s.dir, "update-partial.json") }
func (s store) trackPartial(f *os.File) error {
	var st unix.Stat_t
	if e := unix.Fstat(int(f.Fd()), &st); e != nil {
		return e
	}
	b, e := json.Marshal(partial{filepath.Base(f.Name()), uint64(st.Dev), st.Ino})
	if e != nil {
		return e
	}
	return atomic(s.partialPath(), b, 0600)
}
func (s store) cleanupPartial() error {
	b, e := readPrivate(s.partialPath(), 512)
	if errors.Is(e, os.ErrNotExist) {
		return nil
	}
	if e != nil {
		return e
	}
	var rec partial
	if json.Unmarshal(b, &rec) != nil || filepath.Base(rec.Name) != rec.Name || !strings.HasPrefix(rec.Name, ".reborn-") {
		return rejected
	}
	var st unix.Stat_t
	path := s.path(rec.Name)
	if e = unix.Lstat(path, &st); e == nil {
		if st.Mode&unix.S_IFMT != unix.S_IFREG || st.Nlink != 1 || uint64(st.Dev) != rec.Device || st.Ino != rec.Inode {
			return rejected
		}
		if e = os.Remove(path); e != nil {
			return e
		}
	} else if !errors.Is(e, os.ErrNotExist) {
		return e
	}
	return os.Remove(s.partialPath())
}
