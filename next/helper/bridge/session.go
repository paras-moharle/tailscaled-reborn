package bridge

import (
	"encoding/json"
	"io"
	"net/http"
	"net/netip"
	"net/url"
	"strconv"
	"strings"
	"time"
)

func validOrigin(raw string) bool {
	u, e := url.Parse(raw)
	if e != nil || len(raw) > 512 || u.Scheme != "https" || u.User != nil || u.Hostname() == "" || strings.HasSuffix(u.Host, ":") || strings.ContainsAny(raw, "?#%\\ ") || u.Path != "" && u.Path != "/" {
		return false
	}
	if port := u.Port(); port != "" {
		n, e := strconv.ParseUint(port, 10, 16)
		if e != nil || n == 0 {
			return false
		}
	}
	if _, e := netip.ParseAddr(u.Hostname()); e == nil {
		return true
	}
	if len(u.Hostname()) > 253 || strings.ContainsAny(u.Host, "[]") {
		return false
	}
	for _, label := range strings.Split(u.Hostname(), ".") {
		if len(label) > 63 || !hostLabel.MatchString(label) {
			return false
		}
	}
	return true
}

// Never include a browser handoff in status, diagnostics, files or errors.
func permittedHandoff(raw, control string) bool {
	if len(raw) > 2048 || strings.ContainsAny(raw, "\\ \r\n\t") {
		return false
	}
	u, err := url.Parse(raw)
	if err != nil || u.Scheme != "https" || u.Hostname() == "" || u.User != nil || u.Fragment != "" || u.Path == "" {
		return false
	}
	if control == "" {
		control = "https://controlplane.tailscale.com"
	}
	if !validOrigin(control) {
		return false
	}
	if strings.EqualFold(u.Host, "login.tailscale.com") && strings.EqualFold(strings.TrimSuffix(control, "/"), "https://controlplane.tailscale.com") {
		return true
	}
	c, err := url.Parse(control)
	return err == nil && c.Scheme == "https" && c.User == nil && strings.EqualFold(c.Host, u.Host)
}

type sessionState struct {
	BackendState, AuthURL string
	Self                  *struct {
		ID     string
		UserID int64
	}
}

func session(path, action string, input io.Reader, output io.Writer) error {
	release, lockErr := acquire(path, "transfer", false)
	if lockErr != nil {
		return lockErr
	}
	defer release()
	var guard administration
	scoped := action == "begin" || action == "resume"
	if scoped {
		expected, e := io.ReadAll(io.LimitReader(input, 65))
		if e != nil || len(expected) != 64 {
			return errUnsafe
		}
		guard, e = adminRead(path)
		if e != nil || guard.Revision != string(expected) || guard.Server != "" && !validOrigin(guard.Server) {
			return errUnsafe
		}
	}
	client := socketClient(path)
	read := func() (sessionState, error) {
		var state sessionState
		e := readLocal(path, "status?peers=false", &state)
		return state, e
	}
	before, e := read()
	if e != nil {
		return errUnsafe
	}
	endpoint := "login-interactive"
	switch action {
	case "resume":
		latest, e := adminRead(path)
		if e != nil || latest.Revision != guard.Revision {
			return errUnsafe
		}
		if before.BackendState != "NeedsLogin" || !permittedHandoff(before.AuthURL, guard.Server) {
			return errUnsafe
		}
		return json.NewEncoder(output).Encode(map[string]any{"ok": true, "url": before.AuthURL})
	case "begin", "login":
		action = "login"
		if before.BackendState == "Running" {
			return json.NewEncoder(output).Encode(map[string]any{"ok": true, "alreadyLoggedIn": true, "state": "Running"})
		}
		if before.BackendState != "NeedsLogin" {
			return errUnsafe
		}
	case "logout":
		if before.Self == nil || before.Self.ID == "" || before.Self.UserID <= 0 {
			return errUnsafe
		}
		var expected struct {
			ID     string
			UserID int64
		}
		b, e := io.ReadAll(io.LimitReader(input, 1025))
		if e != nil || len(b) > 1024 || json.Unmarshal(b, &expected) != nil || expected != *before.Self {
			return errUnsafe
		}
		endpoint = "logout"
	default:
		return errUnsafe
	}
	response, e := client.Post(local+endpoint, "application/json", nil)
	if e != nil {
		return errUnsafe
	}
	response.Body.Close()
	if response.StatusCode != http.StatusNoContent {
		return errUnsafe
	}
	deadline := time.Now().Add(12 * time.Second)
	for time.Now().Before(deadline) {
		state, e := read()
		if e != nil {
			return errUnsafe
		}
		if action == "logout" && state.BackendState == "NeedsLogin" {
			return json.NewEncoder(output).Encode(map[string]any{"ok": true, "state": "NeedsLogin"})
		}
		if action == "login" && state.BackendState == "Running" {
			return json.NewEncoder(output).Encode(map[string]any{"ok": true, "alreadyLoggedIn": true, "state": "Running"})
		}
		if action == "login" && state.BackendState == "NeedsLogin" && state.AuthURL != "" {
			if scoped {
				latest, e := adminRead(path)
				if e != nil || latest.Revision != guard.Revision || !permittedHandoff(state.AuthURL, guard.Server) {
					return errUnsafe
				}
			}
			var prefs struct{ ControlURL string }
			if readLocal(path, "prefs", &prefs) != nil || !permittedHandoff(state.AuthURL, prefs.ControlURL) {
				return errUnsafe
			}
			return json.NewEncoder(output).Encode(map[string]any{"ok": true, "url": state.AuthURL})
		}
		time.Sleep(300 * time.Millisecond)
	}
	return errUnsafe
}
