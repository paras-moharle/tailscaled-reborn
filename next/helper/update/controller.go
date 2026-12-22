package update

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"reflect"
	"strconv"
	"strings"
	"time"
)

const home = "/data/adb/tailscale"

func (s store) bin(name string) string { return filepath.Join(s.dir, "bin", name) }

func readPrivate(path string, max int64) ([]byte, error) {
	f, e := regular(path)
	if e != nil {
		return nil, e
	}
	defer f.Close()
	return bounded(f, max)
}

// This controller is a hard link to the independently installed module seed.
// It never depends on the viability of an uncommitted candidate.
func (s store) init() (journal, error) {
	if e := s.prepare(); e != nil {
		return journal{}, e
	}
	j, e := s.load()
	if !errors.Is(e, os.ErrNotExist) {
		if e == nil && j.Pending == "" && j.Current.Digest == "" {
			// Only a newly installed, qualified controller at the exact current
			// digest may authorize migration. Never import a remote-only floor.
			if boot, ok := s.migrationSeed(j); ok {
				j.Current = boot.identity()
				j.Trust = boot
				e = s.save(j)
			}
		}
		return j, e
	}
	seed, e := readPrivate(s.bin("reborn-controller"), maxBinary)
	if e != nil {
		return j, e
	}
	j.Active = digest(seed)
	if raw, err := readPrivate(s.bin("bootstrap.json"), 2*maxMeta); err == nil {
		if !unique(raw) || json.Unmarshal(raw, &j.Trust) != nil || j.Trust.Digest != j.Active || j.Trust.Revision < 1 || len(j.Trust.Root) == 0 {
			return j, rejected
		}
	} else if !errors.Is(err, os.ErrNotExist) {
		return j, err
	}
	if j.Trust.Qualification != nil && !j.Trust.identity().matches(j.Active) {
		return j, incompatible
	}
	if j.Trust.identity().matches(j.Active) {
		if j.Trust.Qualification.Channel != "stable" || !validateEngine(seed, j.Trust.Upstream, j.Trust.Qualification.Source) {
			return j, incompatible
		}
		j.Current = j.Trust.identity()
	}
	if verify(s.live(), j.Active) != nil {
		return j, rejected
	}
	if e = s.stage(j.Active, seed); e != nil {
		return j, e
	}
	return j, s.save(j)
}

type health struct {
	Version      string
	BackendState string
	Self         *struct {
		ID     string
		UserID int64
	}
	TUN *bool
}

func (h health) compatible(next health) bool {
	if next.BackendState == "" {
		return false
	}
	if h.Self != nil && h.Self.ID != "" && (next.Self == nil || *h.Self != *next.Self) {
		return false
	}
	if h.TUN != nil && (next.TUN == nil || *h.TUN != *next.TUN) {
		return false
	}
	if h.BackendState == "Running" {
		return next.BackendState == "Running"
	}
	return h.BackendState == next.BackendState
}
func (s store) status() (health, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 6*time.Second)
	defer cancel()
	var h health
	b, e := exec.CommandContext(ctx, s.bin("tailscale"), "status", "--json", "--peers=false").Output()
	if e != nil || json.Unmarshal(b, &h) != nil || h.BackendState == "" {
		return h, rejected
	}
	return h, nil
}
func (h health) reports(expected string) bool {
	short, _, _ := strings.Cut(h.Version, "-")
	return expected != "" && short == expected
}

func (s store) service(lockfile *os.File, action string) error {
	ctx, cancel := context.WithTimeout(context.Background(), 55*time.Second)
	defer cancel()
	cmd := exec.CommandContext(ctx, filepath.Join(s.dir, "scripts", "tailscaled.service"), action)
	cmd.ExtraFiles = []*os.File{lockfile}
	cmd.Env = []string{"PATH=/system/bin:/system/xbin:/data/adb/magisk:/data/adb/ksu/bin", "REBORN_LOCK_FD=3"}
	return cmd.Run()
}

func (s store) recoveryGuard(lk *os.File) func(journal) error {
	return func(j journal) error {
		if _, e := j.transition(j.Pending, j.Pending == j.Previous); e != nil {
			return e
		}
		if !valid(j.PendingState) || j.Pending == j.Active || j.Pending == j.Quarantine || (j.Pending == j.Previous && j.PendingState != j.RollbackState) || !executable(s.path(j.Active), j.Active) {
			return stateUnsafe
		}
		if e := s.module(); e != nil {
			return e
		}
		if !s.unchanged(j.PendingState) {
			return stateUnsafe
		}
		if e := s.service(lk, "update-quiesce"); e != nil {
			return e
		}
		if !s.unchanged(j.PendingState) {
			return stateUnsafe
		}
		return nil
	}
}

func (s store) restart(lk *os.File, before health, original, target identity, stamp string) probe {
	return func(id string) error {
		expected := target
		if id == original.Digest {
			expected = original
		}
		if !expected.matches(id) || verify(s.live(), id) != nil || !s.allowed() {
			return rejected
		}
		if !s.unchanged(stamp) {
			return stateUnsafe
		}
		if e := s.service(lk, "reactivate"); e != nil {
			return e
		}
		for i := 0; i < 4; i++ {
			now, e := s.status()
			if e == nil && before.compatible(now) && now.reports(expected.Upstream) &&
				s.service(lk, "update-owned") == nil && verify(s.live(), id) == nil {
				if !s.unchanged(stamp) {
					return stateUnsafe
				}
				return nil
			}
			time.Sleep(time.Second)
		}
		return wrongRuntime
	}
}

func (s store) allowed() bool {
	b, e := readPrivate(filepath.Join(s.dir, "run", "daemon.wanted"), 32)
	if e != nil && !errors.Is(e, os.ErrNotExist) {
		return false
	}
	return errors.Is(e, os.ErrNotExist) || strings.TrimSpace(string(b)) == "running"
}

// Serialize metadata writers separately. The lifecycle lock is never held
// across network requests. A stopped daemon remains stopped.
func (j *journal) observe(id string, now int64) {
	if id != j.ObservedDigest || j.ObservedAt <= 0 || now < j.ObservedAt {
		j.ObservedDigest, j.ObservedAt = id, now
	}
}

func (s store) run(ctx context.Context, op string, src source) error {
	return s.execute(ctx, op, src, nil)
}

type approval struct{ Active, Target string }

func readApproval(input io.Reader) (*approval, error) {
	data, e := io.ReadAll(io.LimitReader(input, 513))
	var fields map[string]string
	if e != nil || len(data) > 512 || !unique(data) || json.Unmarshal(data, &fields) != nil || len(fields) != 2 {
		return nil, rejected
	}
	a := approval{fields["Active"], fields["Target"]}
	if !valid(a.Active) || !valid(a.Target) || a.Active == a.Target {
		return nil, rejected
	}
	return &a, nil
}
func (s store) execute(ctx context.Context, op string, src source, confirmed *approval) (retErr error) {
	guard, e := lock(filepath.Join(s.dir, "update.lock"))
	if e != nil {
		return e
	}
	defer guard.Close()
	scheduled := op == "scheduled"
	wasOffline := false
	var a activity
	var job *operation
	if op == "scheduled" || op == "check" || op == "run" || op == "rollback" {
		a = s.activity()
		wasOffline = a.Result == "offline"
		now := time.Now().Unix()
		if op == "scheduled" {
			p, err := s.preferences()
			if err != nil {
				return err
			}
			if !p.due(a, now) {
				return nil
			}
			if p.Mode == "notify" {
				op = "check"
			} else {
				op = "run"
			}
		}
		job, e = s.begin(op != "check")
		if e != nil {
			return e
		}
		ctx = context.WithValue(ctx, monitorKey{}, job)
		src = job.fetch(ctx, src)
		if op != "rollback" {
			a.Attempt = now
		}
		a.Result = "checking"
		defer func() {
			if retErr != nil {
				a.Result = failure(retErr)
				if a.Result == "offline" && a.Failures < 4 {
					a.Failures++
				}
			} else {
				a.Failures = 0
			}
			if err := job.finish(a.Result); err != nil && retErr == nil {
				retErr = err
			}
			if e := s.record(a); e != nil && retErr == nil {
				retErr = e
			}
		}()
		if e = s.record(a); e != nil {
			return e
		}
	}
	j, e := s.init()
	if e != nil {
		return e
	}
	if confirmed != nil && (confirmed.Active != j.Active || !valid(confirmed.Target) || (op != "run" && op != "rollback")) {
		return rejected
	}
	switch op {
	case "inspect":
		if j.Pending != "" {
			return json.NewEncoder(os.Stdout).Encode(map[string]any{"ok": true, "active": j.Active, "contract": 1, "rollback": "", "trusted": false, "recovery": true, "transaction": j.Phase, "history": s.history()})
		}
		if verify(s.live(), j.Active) != nil || verify(s.path(j.Active), j.Active) != nil {
			return rejected
		}
		moduleOK := s.module() == nil
		previous := ""
		if _, err := j.transition(j.Previous, true); err == nil && moduleOK && s.unchanged(j.RollbackState) && valid(j.Previous) && j.Previous != j.Quarantine && verify(s.path(j.Previous), j.Previous) == nil {
			previous = j.Previous
		}
		p, err := s.preferences()
		if err != nil {
			return err
		}
		return s.inspection(j, p, previous, moduleOK)
	case "status":
		fmt.Printf("Active %s  previous %s  pending %t  trusted revision %d\n", j.Active, j.Previous, j.Pending != "", j.Trust.Revision)
		p, e := s.preferences()
		if e != nil {
			return e
		}
		a := s.activity()
		if latest := s.snapshot(); latest.Phase == "restored-awaiting-start" {
			a.Result = latest.Phase
		}
		fmt.Printf("Policy %s every %dh  last attempt %d  last verified %d  upstream %s  result %s\n", p.Mode, p.Hours, a.Attempt, a.Verified, a.Version, a.Result)
		return nil
	case "recover", "recover-prepared":
		if op == "recover-prepared" && (j.Pending == "" || (j.Phase != "prepared" && j.Phase != "quiescing")) {
			return rejected
		}
		lk, e := lock(filepath.Join(s.dir, "lifecycle.lock"))
		if e != nil {
			return e
		}
		defer lk.Close()
		if j.Pending != "" {
			transfers, err := lock(filepath.Join(s.dir, "transfer.lock"))
			if err != nil {
				return transferBusy
			}
			defer transfers.Close()
			s.beforeRestore = s.recoveryGuard(lk)
			if e = s.recover(j, nil); e != nil {
				return e
			}
			job := operation{store: s, progress: s.snapshot()}
			job.Version = j.Current.Upstream
			if j.Current.Contract != nil {
				job.Patch = j.Current.Contract.Patch
			}
			// Pre-start recovery only restored the link. Health is not confirmed.
			_ = job.finish("restored-awaiting-start")
			return nil
		}
		s.collect(j)
		return verify(s.live(), j.Active)
	case "check", "run", "rollback":
	default:
		return rejected
	}
	if j.Pending != "" {
		return pending
	}
	next := j.Previous
	result := map[string]any{"ok": true, "source": "tuf", "updated": false}
	if op != "rollback" {
		if len(j.Trust.Root) == 0 {
			j.Trust.Root, e = readPrivate(s.bin("root.json"), maxMeta)
			if e != nil {
				return upgradeRequired
			}
		}
		c, e := refresh(ctx, src, j.Trust)
		if e != nil {
			return e
		}
		if e = ctx.Err(); e != nil {
			return e
		}
		if pin := os.Getenv("REBORN_EXPECT_VERSION"); pin != "" && strings.TrimPrefix(pin, "v") != c.version {
			return rejected
		}
		if confirmed != nil && confirmed.Target != c.Digest {
			return rejected
		}
		job.Version = c.version
		job.Total = c.info.Length
		if c.Qualification != nil {
			job.Patch = c.Qualification.Patch
		}
		result["patch"] = job.Patch
		result["active"] = j.Active
		result["target"] = c.Digest
		result["contract"] = 1
		result["notify"] = a.Version != c.version || j.Trust.Digest != c.Digest || wasOffline
		a.Verified = time.Now().Unix()
		a.Version = c.version
		a.Result = "current"
		if c.Digest == j.Quarantine {
			a.Result = "quarantined"
		} else if c.Digest != j.Active {
			a.Result = "available"
		}
		result["bytes"] = c.info.Length
		// A legacy journal may acquire its first identity only from a reviewed
		// module seed matching the live digest. A remote feed alone cannot enroll it.
		if !j.Current.matches(j.Active) {
			return upgradeRequired
		}
		if e = s.module(); e != nil {
			return e
		}
		if !executable(s.live(), j.Active) || !executable(s.path(j.Active), j.Active) {
			return rejected
		}
		j.Trust = c.Floor
		now := time.Now().Unix()
		j.observe(c.Digest, now)
		if e = s.save(j); e != nil {
			return e
		}
		next = c.Digest
		if _, e = j.transition(next, false); e != nil {
			return e
		}
		result["revision"] = c.Revision
		result["latest"] = c.version
		result["available"] = next != j.Active && next != j.Quarantine
		result["quarantined"] = next == j.Quarantine
		if op == "check" || next == j.Active || scheduled && next == j.Quarantine {
			return json.NewEncoder(os.Stdout).Encode(result)
		}
		if next == j.Quarantine {
			return quarantined
		}
		if hours, ok := os.LookupEnv("REBORN_SETTLE_HOURS"); ok {
			n, err := strconv.ParseUint(hours, 10, 32)
			if err != nil {
				return rejected
			}
			if now-j.ObservedAt < int64(n)*3600 {
				a.Result = "settling"
				result["settling"] = true
				return json.NewEncoder(os.Stdout).Encode(result)
			}
		}
		if !s.allowed() {
			return paused
		}
		// Avoid downloading while another owner already excludes activation.
		// Release both immediately and acquire again at the activation fence.
		if e = s.preflight(); e != nil {
			return e
		}
		if e = s.cleanupPartial(); e != nil {
			return e
		}
		if e = s.space(c.info.Length); e != nil {
			return e
		}
		a.Result = "downloading"
		if e = s.record(a); e != nil {
			return e
		}
		if e = job.phase("downloading"); e != nil {
			return e
		}
		b, e := c.download(ctx, src)
		if e != nil {
			return e
		}
		if !validateEngine(b, c.version, c.Qualification.Source) {
			return rejected
		}
		if e = job.phase("staging"); e != nil {
			return e
		}
		if e = s.stage(next, b); e != nil {
			return e
		}
	}
	if op == "rollback" && j.Fallback.matches(next) {
		job.Version = j.Fallback.Upstream
		job.Patch = j.Fallback.Contract.Patch
	}
	if e = job.phase("waiting"); e != nil {
		return e
	}
	if confirmed != nil && confirmed.Target != next {
		return rejected
	}
	if !valid(next) {
		return errors.New("no verified fallback")
	}
	lk, e := lock(filepath.Join(s.dir, "lifecycle.lock"))
	if e != nil {
		return e
	}
	defer lk.Close()
	if !s.allowed() {
		return paused
	}
	if verify(s.live(), j.Active) != nil || ctx.Err() != nil {
		return rejected
	}
	transfers, err := lock(filepath.Join(s.dir, "transfer.lock"))
	if err != nil {
		return transferBusy
	}
	defer transfers.Close()
	if mod := os.Getenv("TS_MOD_DIR"); mod != "" {
		for _, flag := range []string{"disable", "remove"} {
			if _, err := os.Lstat(filepath.Join(mod, flag)); !errors.Is(err, os.ErrNotExist) {
				return rejected
			}
		}
	}
	// Re-read only after update → lifecycle → transfer exclusion.
	fresh, e := s.load()
	if e != nil || !reflect.DeepEqual(fresh, j) {
		return rejected
	}
	if e = s.module(); e != nil {
		return e
	}
	target, e := j.transition(next, op == "rollback")
	if e != nil {
		return e
	}
	if next == j.Quarantine || !executable(s.path(next), next) || !executable(s.path(j.Active), j.Active) || !executable(s.live(), j.Active) {
		return rejected
	}
	before, e := s.status()
	if e != nil || (before.BackendState == "Running" && (before.Self == nil || before.Self.ID == "" || before.TUN == nil)) || !before.reports(j.Current.Upstream) || s.service(lk, "update-owned") != nil {
		return wrongRuntime
	}
	switch before.BackendState {
	case "Running":
		if before.Self == nil || before.Self.ID == "" || before.TUN == nil {
			return wrongRuntime
		}
	case "Stopped", "NeedsLogin":
	default:
		return settling
	}
	stamp, e := s.fingerprint()
	if e != nil || op == "rollback" && stamp != j.RollbackState {
		return stateUnsafe
	}
	if ctx.Err() != nil || !s.allowed() {
		return rejected
	}
	if e = job.seal(); e != nil {
		return e
	}
	a.Result = "activating"
	if e = s.record(a); e != nil {
		return e
	}
	j.PendingState = stamp
	s.beforeRestore = s.recoveryGuard(lk)
	// Journal the pending transition before interrupting a healthy daemon.
	s.beforeSwitch = func(p journal) error {
		if err := s.module(); err != nil {
			return err
		}
		if !executable(s.live(), p.Active) || !executable(s.path(p.Pending), p.Pending) || !s.unchanged(p.PendingState) {
			return rejected
		}
		if !s.allowed() || ctx.Err() != nil {
			return rejected
		}
		current, err := s.load()
		if err != nil || !reflect.DeepEqual(current, p) {
			return rejected
		}
		if _, err = p.transition(p.Pending, op == "rollback"); err != nil {
			return err
		}
		if err = s.service(lk, "update-quiesce"); err != nil {
			return err
		}
		if !s.unchanged(p.PendingState) {
			return stateUnsafe
		}
		return nil
	}
	checkHealth := s.restart(lk, before, j.Current, target, stamp)
	if e = s.activate(j, next, func(id string) error {
		if id == j.Active {
			_ = job.phase("recovering")
		} else {
			_ = job.phase("checking-health")
		}
		return checkHealth(id)
	}); e != nil {
		return e
	}
	committed, e := s.load()
	if e != nil || committed.Pending != "" || committed.Active != next || verify(s.live(), next) != nil {
		return rejected
	}
	result["contract"] = 1
	result["active"] = next
	a.Result = "activated"
	if op == "rollback" {
		a.Result = "rolled-back"
	}
	result["updated"] = true
	result["available"] = false
	return json.NewEncoder(os.Stdout).Encode(result)
}

func Main(args []string) int {
	if os.Geteuid() != 0 || len(args) != 1 {
		return 2
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Minute)
	defer cancel()
	op := args[0]
	s := store{dir: home}
	switch op {
	case "progress", "watch":
		for {
			v := s.observeProgress()
			if json.NewEncoder(os.Stdout).Encode(v) != nil {
				return 1
			}
			if op == "progress" || !v.Active {
				return 0
			}
			select {
			case <-ctx.Done():
				return 1
			case <-time.After(time.Second):
			}
		}
	case "history":
		if json.NewEncoder(os.Stdout).Encode(s.history()) != nil {
			return 1
		}
		return 0
	case "cancel":
		b, e := bounded(os.Stdin, 66)
		if e != nil || s.stopUpdate(strings.TrimSpace(string(b))) != nil {
			fmt.Fprintln(os.Stderr, "No matching cancellable operation.")
			return 1
		}
		return 0
	}
	if op == "policy" {
		if e := (store{dir: home}).writePolicy(os.Stdin); e != nil {
			return 1
		}
		return 0
	}
	var confirmed *approval
	if op == "confirm-apply" || op == "confirm-rollback" {
		var e error
		confirmed, e = readApproval(os.Stdin)
		if e != nil {
			return 2
		}
		if op == "confirm-apply" {
			op = "run"
		} else {
			op = "rollback"
		}
	}
	if err := (store{dir: home}).execute(ctx, op, remote, confirmed); err != nil {
		// Do not echo remote errors, metadata, endpoints or user identity.
		if confirmed != nil {
			_ = json.NewEncoder(os.Stdout).Encode(map[string]any{"ok": false, "contract": 1, "reason": failure(err)})
			return 1
		}
		fmt.Fprintf(os.Stderr, "Reborn update unconfirmed (%s). Check reborn update inspect.\n", failure(err))
		return 1
	}
	return 0
}
