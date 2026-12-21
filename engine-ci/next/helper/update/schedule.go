package update

import (
	"encoding/json"
	"errors"
	"golang.org/x/sys/unix"
	"io"
	"os"
	"path/filepath"
	"strconv"
)

type schedule struct {
	Mode  string `json:"mode"`
	Hours int    `json:"hours"`
}

func (p schedule) valid() bool {
	return (p.Mode == "manual" || p.Mode == "notify" || p.Mode == "automatic") && p.Hours >= 24 && p.Hours <= 168
}

type activity struct {
	Failures int    `json:"failures,omitempty"`
	Attempt  int64  `json:"attempt"`
	Verified int64  `json:"verified"`
	Version  string `json:"version"`
	Result   string `json:"result"`
}

func (p schedule) due(a activity, now int64) bool {
	if !p.valid() || p.Mode == "manual" {
		return false
	}
	return a.Attempt <= 0 || a.Attempt > now || now >= p.next(a)
}
func (p schedule) next(a activity) int64 {
	if !p.valid() || p.Mode == "manual" || a.Attempt <= 0 {
		return 0
	}
	delay := int64(p.Hours) * 3600
	// Keep the first daily retry. Spread repeated outages across a bounded window.
	if a.Result == "offline" && a.Failures > 1 {
		delay += int64(min(4, a.Failures)-1)*3600 + a.Attempt%901
	}
	return a.Attempt + delay
}
func (s store) preferences() (schedule, error) {
	b, e := readPrivate(filepath.Join(s.dir, "update-policy.json"), 256)
	if errors.Is(e, os.ErrNotExist) {
		p := schedule{"notify", 24}
		if os.Getenv("TS_UPDATE_AUTO") == "false" {
			p.Mode = "manual"
		}
		if h, e := strconv.Atoi(os.Getenv("TS_UPDATE_INTERVAL_HOURS")); e == nil && h >= 24 && h <= 168 {
			p.Hours = h
		}
		return p, nil
	}
	var p schedule
	if e != nil || !unique(b) || json.Unmarshal(b, &p) != nil {
		return schedule{}, rejected
	}
	// Preserve legacy policy intent without rewriting the user's file.
	if p.Hours >= 6 && p.Hours < 24 {
		p.Hours = 24
	}
	if !p.valid() {
		return schedule{}, rejected
	}
	return p, nil
}
func (s store) writePolicy(in io.Reader) error {
	guard, e := lock(filepath.Join(s.dir, "update.lock"))
	if e != nil {
		return e
	}
	defer guard.Close()
	b, e := bounded(in, 256)
	var p schedule
	var fields map[string]json.RawMessage
	if e != nil || !unique(b) || json.Unmarshal(b, &p) != nil || !p.valid() || json.Unmarshal(b, &fields) != nil || fields["mode"] == nil || fields["hours"] == nil {
		return rejected
	}
	if raw, ok := fields["expected"]; ok {
		var expected schedule
		var keys map[string]json.RawMessage
		if len(fields) != 3 || json.Unmarshal(raw, &expected) != nil || !expected.valid() ||
			json.Unmarshal(raw, &keys) != nil || len(keys) != 2 || keys["mode"] == nil || keys["hours"] == nil {
			return rejected
		}
		now, err := s.preferences()
		if err != nil || now != expected {
			return rejected
		}
	} else if len(fields) != 2 {
		return rejected
	}
	b, e = json.Marshal(p)
	if e != nil {
		return e
	}
	if e = atomic(filepath.Join(s.dir, "update-policy.json"), b, 0600); e != nil {
		return e
	}
	actual, e := s.preferences()
	if e != nil || actual != p {
		return rejected
	}
	return json.NewEncoder(os.Stdout).Encode(actual)
}
func (s store) activity() activity {
	var a activity
	if b, e := readPrivate(filepath.Join(s.dir, "update-result.json"), 1024); e == nil {
		_ = json.Unmarshal(b, &a)
	}
	return a
}
func (s store) record(a activity) error {
	b, e := json.Marshal(a)
	if e != nil {
		return e
	}
	return atomic(filepath.Join(s.dir, "update-result.json"), b, 0600)
}

var quarantined = errors.New("candidate quarantined")
var offline = errors.New("network unavailable")
var transferBusy = errors.New("transfer active")
var incompatible = errors.New("incompatible engine")

func failure(e error) string {
	switch {
	case errors.Is(e, quarantined):
		return "quarantined"
	case errors.Is(e, cancelled):
		return "cancelled"
	case errors.Is(e, expired):
		return "expired"
	case errors.Is(e, paused):
		return "paused"
	case errors.Is(e, pending):
		return "recovery-required"
	case errors.Is(e, settling):
		return "daemon-not-settled"
	case errors.Is(e, busy):
		return "operation-busy"
	case errors.Is(e, offline):
		return "offline"
	case errors.Is(e, transferBusy):
		return "busy"
	case errors.Is(e, upgradeRequired):
		return "module-upgrade-required"
	case errors.Is(e, stateUnsafe):
		return "state-review-required"
	case errors.Is(e, wrongRuntime):
		return "runtime-mismatch"
	case errors.Is(e, incompatible):
		return "incompatible"
	case errors.Is(e, os.ErrPermission):
		return "permission"
	case errors.Is(e, unix.ENOSPC):
		return "storage"
	case errors.Is(e, rejected), errors.Is(e, missing):
		return "verification"
	default:
		return "unconfirmed"
	}
}
func (s store) space(n int64) error {
	var stat unix.Statfs_t
	if e := unix.Statfs(s.dir, &stat); e != nil {
		return e
	}
	if stat.Bsize <= 0 || stat.Bavail < uint64((n+(8<<20))/int64(stat.Bsize)+1) {
		return unix.ENOSPC
	}
	return nil
}
